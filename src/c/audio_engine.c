/*
 * audio_engine.c — C 语言音频播放内核（JNI DLL）
 *
 * 职责：直接调用 Windows 底层多媒体 API（winmm.dll 的 waveOut 系列函数）
 *       播放 WAV/PCM 音频，实现播放/暂停/恢复/停止/音量/进度查询。
 * 被 Java 通过 JNI 调用，是整个播放器的"发声器官"。
 *
 * 编译（MSVC，VS2026）：
 *   cl /nologo /LD /O2 /Fe:audio_engine.dll audio_engine.c winmm.lib
 *   /I "%JAVA_HOME%\include" /I "%JAVA_HOME%\include\win32"
 */
#include <jni.h>
#define INITGUID
#include <windows.h>
#include <audioclient.h>
#include <mmdeviceapi.h>
#include <avrt.h>
#include <mmsystem.h>
#include <stdio.h>
#include <stdarg.h>

/* WASAPI 接口/类 GUID：新版 SDK 头文件只声明不定义（定义被移出 uuid.lib），
   此处按标准值手工定义，供 wasapi_start 使用 */
const GUID IID_IAudioClient_x        = {0x1CB9AD4C,0xDBFA,0x4C32,{0xB1,0x78,0xC2,0xF5,0x68,0xA7,0x03,0xB2}};
const GUID IID_IAudioRenderClient_x  = {0xC2947FC8,0x9799,0x4E5D,{0xA9,0x90,0xFA,0xE4,0xFE,0x42,0xD2,0xE0}};
const GUID IID_IMMDeviceEnumerator_x= {0xA95664D2,0x9614,0x4F35,{0xA7,0x46,0xDE,0x8D,0xB6,0x36,0x17,0xE6}};
const GUID CLSID_MMDeviceEnumerator_x={0xBCDE0395,0xE52F,0x467C,{0x8E,0x3D,0xC4,0x57,0x92,0x91,0x69,0x2E}};
#define IID_IAudioClient        IID_IAudioClient_x
#define IID_IAudioRenderClient  IID_IAudioRenderClient_x
#define IID_IMMDeviceEnumerator IID_IMMDeviceEnumerator_x
#define CLSID_MMDeviceEnumerator CLSID_MMDeviceEnumerator_x
#include <math.h>

/* dr_libs：MP3/FLAC 直接解码（整块加载，替代 Java→ffmpeg→WAV 预转码） */
#define DR_MP3_IMPLEMENTATION
#include "dr_mp3.h"
#define DR_FLAC_IMPLEMENTATION
#include "dr_flac.h"

/* ---------- 诊断日志（release 默认关；排查"响一会没声/卡顿"时把 diag_on 改 1 重编译） ---------- */
static int diag_on = 0;   /* 0=关 1=开 */
static void diag_log(const char *fmt, ...) {
    if (!diag_on) return;
    FILE *f = fopen("audio_diag.log", "a");
    if (!f) return;
    SYSTEMTIME st; GetLocalTime(&st);
    fprintf(f, "%02d:%02d:%02d.%03d ", st.wHour, st.wMinute, st.wSecond, st.wMilliseconds);
    va_list ap; va_start(ap, fmt);
    vfprintf(f, fmt, ap);
    va_end(ap);
    fprintf(f, "\n");
    fclose(f);
}

/* ---------- 常量 ---------- */
#define MAX_BUFFERS 4        /* 环形缓冲个数 */
#define BUF_SIZE    65536    /* 每个缓冲 64KB */

#define STATE_STOPPED 0
#define STATE_PLAYING 1
#define STATE_PAUSED  2

/* ---------- 前置声明 ---------- */
static int pick_best_output(void);
static MMRESULT open_best_output(HWAVEOUT *hwo, const WAVEFORMATEX *fmt);
static void reopen_output(void);
static DWORD WINAPI reopen_thread_proc(LPVOID p);
static int wasapi_start(void);
static void wasapi_stop(void);
static void wasapi_reopen(void);

/* ---------- 全局播放上下文（单实例播放器） ---------- */
static volatile LONG g_volEverSet = 0;   /* Java 是否显式设置过音量（未设置时按 100%） */
static struct {
    WAVEFORMATEX fmt;
    BYTE *data;             /* 整段 PCM 原始数据（seek 依赖它保持原始，不污染） */
    DWORD dataSize;
    DWORD pos;              /* 已提交给声卡的字节位置 */
    volatile LONG playedPos; /* 实际已播放到的字节位置（由 WOM_DONE 回调更新） */
    HWAVEOUT hwo;
    WAVEHDR  hdr[MAX_BUFFERS];
    BYTE ring[MAX_BUFFERS][BUF_SIZE];     /* 环形缓冲池（4×64KB），替代全量输出缓冲 */
    DWORD ringEnd[MAX_BUFFERS];           /* 每个槽已处理到的末尾位置（频谱定位用） */
    volatile LONG ringBusy[MAX_BUFFERS];  /* 槽占用标记：0 空闲 1 在途 */
    volatile LONG state;
    volatile LONG volume;   /* 0-100 */
    volatile BOOL closing;  /* 正在关闭，回调忽略一切 */
    DWORD bytesPerSec;
    DWORD pendingBuffers;   /* 仍在声卡队列中的缓冲数 */
    DWORD watchLastPos;     /* 看门狗：上次查询的播放位置 */
    int   watchStallTicks;  /* 看门狗：位置未推进的连续查询次数 */
    int   watchFailCnt;     /* 看门狗：连续恢复失败计数（退避用） */

    /* ---------- WASAPI 后端（waveOut 之上，优先尝试，失败回退 waveOut） ---------- */
    int   backend;          /* 0=waveOut 1=WASAPI */
    IAudioClient    *wcl;   /* WASAPI 音频客户端 */
    IAudioRenderClient *wrc;/* 渲染缓冲接口 */
    HANDLE wevt;            /* 引擎事件（每个缓冲周期触发） */
    HANDLE wthread;         /* 音频填充线程 */
    volatile LONG wthreadRun;   /* 1=线程运行 0=请退出 */
    CRITICAL_SECTION wlock; /* 保护 GetBuffer/ReleaseBuffer/Reset 与 pos 更新 */
    UINT32 wbufFrames;      /* 引擎缓冲帧数（GetBufferSize） */
    DWORD  wFsOut;          /* 引擎输出采样率 */
    WORD   wChOut;          /* 引擎输出通道数 */
    int    wFloat;          /* 引擎样本格式：1=32bit float 0=PCM */
    int    wBitsOut;        /* PCM 输出位深：16 或 24（24 = 臻境 24bit 输出链路） */
    double wRatio;          /* 源采样率 / 引擎采样率 */
    double wPitchRatio;      /* 变调目标比例 2^(半音/12)，1.0=不变 */
    double wPitchCur;        /* 变调当前平滑比例（向 target 指数趋近，防切换爆音） */
    double wLpfL, wLpfR;     /* 抗混叠一阶低通状态（升key时压镜像） */
    /* WSOLA 实时变调状态（v2：时长不变、音质干净） */
    double wsolaSrcPos;       /* WSOLA 源端读取位置（样本，双声道） */
    float  *wsolaOverlapL;    /* 上一帧尾重叠缓冲（L） */
    float  *wsolaOverlapR;    /* 上一帧尾重叠缓冲（R） */
    int     wsolaOverlapN;    /* 重叠缓冲长度（样本数） */
    int     wsolaInit;        /* 初始化标志 */
    volatile LONG wVol;     /* 音量 0-100（线程内转数字增益） */
    float  *wfBuf;          /* 重采样+格式转换后的输出缓冲（float） */
    short  *wtmp;           /* EQ 前临时缓冲（双声道短整型） */
    DWORD  wcapFrames;      /* wfBuf/wtmp 容量（帧数，按引擎缓冲上限） */
    volatile LONG wFinish;  /* 数据已全部提交，等待引擎播空 */
    double wSrcPos;         /* 源数据帧游标（double 精确，防长时间播放漂移） */
} g_ctx;

/* ---------- 十段均衡器（RBJ peaking 双二阶滤波器，2.0 专业音效） ---------- */
#define EQ_BANDS 10
#define EQ_CH    2
static const double EQ_FREQS[EQ_BANDS] = { 31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0 };

typedef struct {
    double b0, b1, b2, a1, a2;   /* 滤波器系数 */
    double x1, x2, y1, y2;       /* 延迟状态 */
} Biquad;

static Biquad g_eq[EQ_BANDS][EQ_CH];
static double g_eqGain[EQ_BANDS] = {0,0,0,0,0,0,0,0,0,0};
static int g_eqEnabled = 0;
static int g_effect = 0;   /* 音效：0=关 2=环绕 4=人声增强 5=混响 6=杜比 7=去伴奏 8=黑胶 9=磁带 10=电子管 11=HRTF虚拟环绕 */
static int g_balance = 0;  /* 声道平衡：-100 全左 ~ 0 居中 ~ +100 全右 */

/* 黑胶模拟（g_effect==8）状态：高频滚降低通 + rumble 低通 + xorshift PRNG + 爆豆计时器 */
static double g_vn_lpL = 0.0, g_vn_lpR = 0.0;   /* 高频滚降一阶低通状态（约 10kHz） */
static double g_vn_rmL = 0.0, g_vn_rmR = 0.0;   /* rumble 低频低通状态（约 40Hz） */
static unsigned int g_vn_rng = 0x9E3779B9u;     /* xorshift32 伪随机种子 */
static int g_vn_crackTimer = 0;                 /* 距下次爆豆的采样数 */
static double g_vn_crackEnv = 0.0;              /* 爆豆脉冲当前包络 */

/* HRTF 虚拟环绕（g_effect==11）状态：短延迟线（存 head shadow 低通后信号）+ 低通状态 */
static double g_hrtfBufL[8192], g_hrtfBufR[8192];
static int g_hrtfIdx = 0;
static double g_hrtfHsL = 0.0, g_hrtfHsR = 0.0; /* head shadow 一阶低通状态（约 2.8kHz） */

/* 臻境超解析（g_superRes==1）：DSP 加工型音质档 —— 高频重建（谐波激励）+ 瞬态恢复。
   与 bit-perfect 直通互斥（直通时 eq_process 整段跳过）。 */
static int g_superRes = 0;
static double g_srFs = 0.0;                       /* 系数对应的采样率（切歌重算） */
static double g_srA1 = 0.0, g_srA2 = 0.0, g_srA3 = 0.0;   /* 6k/12k/10k 一阶高通系数 */
static double g_srX1[2], g_srY1[2];               /* 6kHz 高通状态（取上频段内容） */
static double g_srX2[2], g_srY2[2];               /* 12kHz 高通状态（谐波去低频） */
static double g_srX3[2], g_srY3[2];               /* 10kHz 高通状态（空气感提亮） */
static double g_srEnvFast[2], g_srEnvSlow[2];     /* 快/慢双包络（瞬态检测） */
static double g_srFastDecay = 0.989;              /* 快包络释放（约 2ms @44.1k） */
static double g_srSlowAtt = 0.0011;               /* 慢包络跟随（约 20ms @44.1k） */

/* ---------- 实时母带总线（g_masterOn：0=关 1=轻 2=中 3=强 4=中国风） ----------
   每首歌播放时轻量过一遍「一键母带」链路：三路分频（低/中/高）各自的压缩 + M/S 声场加宽 + 软限幅。
   串联在 EQ/音效/超解析之后，作为输出前的最后一级总线；bit-perfect 直通时整体跳过。 */
static int g_masterOn = 0;
static double g_mFs = 0.0;                        /* 分频器系数对应的采样率 */
static Biquad g_mLowL, g_mLowR;                   /* 低通 200Hz（低频段） */
static Biquad g_mHighL, g_mHighR;                 /* 高通 4kHz（高频段） */
static Biquad g_mHarmL, g_mHarmR;                 /* 高通 8kHz（中国风档的泛音激励滤芯） */
static double g_mEnvLow[2], g_mEnvMid[2], g_mEnvHigh[2];   /* 各段包络（压缩检测） */
static double g_mRel = 0.9993;                    /* 包络释放（约 150ms @44.1k） */
static const double M_THRESH_DB[5] = { 0.0, -13.0, -9.0, -6.0, -11.0 };  /* 中频段压缩阈值 */
static const double M_RATIO[5]     = { 1.0, 1.3, 1.6, 2.0, 1.35 };       /* 各档压缩比（中国风档轻压，保人声起伏） */
static const double M_WIDTH[5]     = { 1.0, 1.18, 1.26, 1.38, 1.14 };     /* 各档声场加宽（中国风略收，人声要集中） */
static const double M_MAKEUP_DB[5] = { 0.0, 1.5, 2.5, 3.8, 2.2 };        /* 进链路前的整体增益（抬响度/密度） */
static const double M_LOW_DB[5]    = { 0.0, 3.5, 4.5, 5.5, 4.2 };        /* 低频段补偿（鼓/贝斯要沉） */
static const double M_MID_DB[5]    = { 0.0, 1.2, 1.8, 2.4, 1.8 };        /* 中频段补偿（人声立起来） */
static const double M_HIGH_DB[5]   = { 0.0, 1.2, 1.8, 2.4, 1.3 };
static const double M_HARM_GAIN[5] = { 0.0, 0.0, 0.0, 0.0, 5.0 };         /* 中国风档泛音激励量 */


/* xorshift32：-1~1 白噪声（黑胶 hiss/rumble/crackle 用，零成本无表） */
static inline double vinyl_rng(void) {
    unsigned int x = g_vn_rng;
    x ^= x << 13; x ^= x >> 17; x ^= x << 5;
    g_vn_rng = x;
    return (double)(x & 0xFFFFFF) / 8388608.0 - 1.0;
}
/* side 高通状态（环绕/杜比只展宽中高频，低频保持 mono 防相位飘） */
static double g_hpYoL = 0.0, g_hpYoR = 0.0;   /* 高通输出 y[n-1] */
static double g_hpXiL = 0.0, g_hpXiR = 0.0;   /* 高通输入 x[n-1] */

/* 简易混响（Schroeder 改进版：4 comb + 2 allpass + comb 内低通阻尼）状态 */
#define REV_DELAY_MAX 16384
static double *g_revBufL = NULL;
static double *g_revBufR = NULL;
static int g_revIdx = 0;
static int g_revD[4] = {0,0,0,0};         /* 4 条 comb 延迟（质数间隔防共振） */
static double g_revFB[4] = {0.0,0.0,0.0,0.0};   /* 反馈系数 */
static int g_revA1 = 0, g_revA2 = 0;      /* 2 条 allpass 延迟 */
static double g_revDampL = 0.0, g_revDampR = 0.0;  /* comb 低通阻尼状态 */

/* ---------- 4.1.4 专业混响台参数（独立通路，与旧 g_effect==5 兼容） ---------- */
static volatile LONG g_revOn = 0;         /* 独立混响开关 0/1 */
static int   g_revMode = 0;               /* 0房间 1大厅 2板式 3弹簧 4教堂 */
static double g_revWet = 0.35;            /* 湿声比例 0~1 */
static double g_revPreMs = 0.0;           /* 预延迟 ms */
static double g_revDecay = 1.8;           /* 衰减时间 s */
static double g_revDamp = 0.30;           /* 高频阻尼 0~1 */
static double *g_preL = NULL, *g_preR = NULL;   /* 预延迟线 */
static int g_preDelay = 0;               /* 预延迟采样数 */
static int g_preIdx = 0;
static double g_rev2D[4] = {0,0,0,0};     /* 新通路 comb 延迟（按模式预设） */
static double g_rev2FB[4] = {0,0,0,0};   /* 新通路反馈（按衰减缩放） */
static int g_rev2A1 = 0, g_rev2A2 = 0;
static double g_rev2DampL = 0.0, g_rev2DampR = 0.0;
static double *g_rev2BufL = NULL, *g_rev2BufR = NULL;
static int g_rev2Idx = 0;

/* 复位混响延迟线（播放/跳转时调用，防止残留回声） */
static void reverb_init(double fs) {
    if (!g_revBufL) {
        g_revBufL = (double *)calloc(REV_DELAY_MAX, sizeof(double));
        g_revBufR = (double *)calloc(REV_DELAY_MAX, sizeof(double));
    }
    if (g_revBufL) memset(g_revBufL, 0, REV_DELAY_MAX * sizeof(double));
    if (g_revBufR) memset(g_revBufR, 0, REV_DELAY_MAX * sizeof(double));
    g_revIdx = 0;
    g_revDampL = g_revDampR = 0.0;
    /* 4 条 comb：29.7 / 37.1 / 41.1 / 43.7 ms（质数尾数，回声不重叠） */
    double dl[4] = {0.0297, 0.0371, 0.0411, 0.0437};
    double fb[4] = {0.76, 0.74, 0.72, 0.70};
    for (int i = 0; i < 4; i++) {
        int d = (int)(dl[i] * fs);
        if (d < 1) d = 1;
        if (d >= REV_DELAY_MAX) d = REV_DELAY_MAX - 1;
        g_revD[i] = d;
        g_revFB[i] = fb[i];
    }
    g_revA1 = (int)(0.0050 * fs); if (g_revA1 < 1) g_revA1 = 1;
    g_revA2 = (int)(0.0017 * fs); if (g_revA2 < 1) g_revA2 = 1;
    if (g_revA1 >= REV_DELAY_MAX) g_revA1 = REV_DELAY_MAX - 1;
    if (g_revA2 >= REV_DELAY_MAX) g_revA2 = REV_DELAY_MAX - 1;
}

/* 4.1.4：专业混响台通路初始化——按模式预设 comb 延迟，按衰减缩放反馈，建预延迟线 */
static void rev2_setup(double fs) {
    if (!g_rev2BufL) {
        g_rev2BufL = (double *)calloc(REV_DELAY_MAX, sizeof(double));
        g_rev2BufR = (double *)calloc(REV_DELAY_MAX, sizeof(double));
        g_preL = (double *)calloc(REV_DELAY_MAX, sizeof(double));
        g_preR = (double *)calloc(REV_DELAY_MAX, sizeof(double));
    }
    if (g_rev2BufL) memset(g_rev2BufL, 0, REV_DELAY_MAX * sizeof(double));
    if (g_rev2BufR) memset(g_rev2BufR, 0, REV_DELAY_MAX * sizeof(double));
    if (g_preL) memset(g_preL, 0, REV_DELAY_MAX * sizeof(double));
    if (g_preR) memset(g_preR, 0, REV_DELAY_MAX * sizeof(double));
    g_rev2Idx = 0; g_preIdx = 0;
    g_rev2DampL = g_rev2DampR = 0.0;

    /* 4 条 comb 基础延迟（秒）：按空间类型分档 */
    static const double room[4]  = {0.0110, 0.0130, 0.0170, 0.0190};
    static const double hall[4]  = {0.0297, 0.0371, 0.0411, 0.0437};
    static const double plate[4] = {0.0210, 0.0230, 0.0270, 0.0310};
    static const double spring[4]= {0.0080, 0.0100, 0.0120, 0.0140};
    static const double cat[4]   = {0.0350, 0.0410, 0.0470, 0.0530};
    const double *dl = hall;
    switch (g_revMode) {
        case 0: dl = room;   break;
        case 2: dl = plate; break;
        case 3: dl = spring; break;
        case 4: dl = cat;    break;
        default: dl = hall; break;
    }
    /* 反馈基准：房间/弹簧偏干，大厅/教堂偏湿；再按衰减时间线性抬升，封顶 0.88 防自激 */
    double fbBase = 0.62;
    if (g_revMode == 1) fbBase = 0.74;
    else if (g_revMode == 2) fbBase = 0.70;
    else if (g_revMode == 3) fbBase = 0.58;
    else if (g_revMode == 4) fbBase = 0.78;
    double fbScale = 0.65 + g_revDecay / 6.0;   /* decay 0.5s→0.73  6s→1.65 */
    for (int i = 0; i < 4; i++) {
        int d = (int)(dl[i] * fs);
        if (d < 1) d = 1;
        if (d >= REV_DELAY_MAX) d = REV_DELAY_MAX - 1;
        g_rev2D[i] = d;
        double fb = fbBase * fbScale;
        if (fb > 0.88) fb = 0.88;
        if (fb < 0.45) fb = 0.45;
        g_rev2FB[i] = fb;
    }
    g_rev2A1 = (int)(0.0050 * fs); if (g_rev2A1 < 1) g_rev2A1 = 1;
    g_rev2A2 = (int)(0.0017 * fs); if (g_rev2A2 < 1) g_rev2A2 = 1;
    if (g_rev2A1 >= REV_DELAY_MAX) g_rev2A1 = REV_DELAY_MAX - 1;
    if (g_rev2A2 >= REV_DELAY_MAX) g_rev2A2 = REV_DELAY_MAX - 1;
    g_preDelay = (int)(g_revPreMs / 1000.0 * fs);
    if (g_preDelay < 0) g_preDelay = 0;
    if (g_preDelay >= REV_DELAY_MAX) g_preDelay = REV_DELAY_MAX - 1;
}

/* comb 滤波（带低通阻尼）：y = buf[read]；buf[write] = x + fb * damped */
static inline double comb(double *buf, int writeIdx, int delay, double fb,
                          double damp, double *dampState, double x) {
    int read = writeIdx - delay;
    if (read < 0) read += REV_DELAY_MAX;
    double y = buf[read];
    double lp = *dampState + damp * (y - *dampState);   /* 一阶低通：高频尾音更快衰减 */
    *dampState = lp;
    buf[writeIdx] = x + fb * lp;
    return y;
}

/* allpass 滤波 */
static inline double allpass(double *buf, int writeIdx, int delay, double g, double x) {
    int read = writeIdx - delay;
    if (read < 0) read += REV_DELAY_MAX;
    double z = buf[read];
    buf[writeIdx] = x + g * z;
    return -g * x + z;
}

/* 软削波：|x| 超 0.9 后 tanh 柔和压缩，替代硬截断（消爆音、保泛音） */
static inline double soft_clip(double x) {
    double t = 0.9;
    if (x >  t) return  t + (1.0 - t) * tanh((x -  t) / (1.0 - t));
    if (x < -t) return -t - (1.0 - t) * tanh((-x - t) / (1.0 - t));
    return x;
}

/* ---------- 24bit 输出：16bit 域样本 → 24bit（左移 8 位）+ TPDF 抖动 ----------
   源是 16bit 时信息量不变，但把最后一道量化从 16bit 抬到 24bit 并加抖动，
   EQ/超解析处理后的细微尾音不会被 16bit 台阶吃掉，听感更顺滑。 */
static inline double tpdf_dither(void) {
    static unsigned int s = 0x1234567u;
    s ^= s << 13; s ^= s >> 17; s ^= s << 5;
    double a = (double)(s & 0xFFFFFFu) / 8388607.5 - 1.0;    /* -1..1 */
    s ^= s << 13; s ^= s >> 17; s ^= s << 5;
    double b = (double)(s & 0xFFFFFFu) / 8388607.5 - 1.0;
    return (a - b) * 0.5;   /* TPDF，幅度 1 个 24bit LSB */
}

/* 把 ±32768 域的样本写成 3 字节小端 24bit PCM */
static inline void store_pcm24(unsigned char *p, double v, double dither) {
    double s = v * 256.0 + dither;
    if (s > 8388607.0) s = 8388607.0;
    if (s < -8388608.0) s = -8388608.0;
    int i = (int)s;
    p[0] = (unsigned char)(i & 0xFF);
    p[1] = (unsigned char)((i >> 8) & 0xFF);
    p[2] = (unsigned char)((i >> 16) & 0xFF);
}

/* RBJ cookbook：peaking EQ 系数 */
static void biquad_peaking(Biquad *b, double fs, double f0, double Q, double gainDb) {
    double A = pow(10.0, gainDb / 40.0);
    double w0 = 2.0 * 3.14159265358979 * f0 / fs;
    double alpha = sin(w0) / (2.0 * Q);
    double a0 = 1.0 + alpha / A;
    b->b0 = (1.0 + alpha * A) / a0;
    b->b1 = (-2.0 * cos(w0)) / a0;
    b->b2 = (1.0 - alpha * A) / a0;
    b->a1 = (-2.0 * cos(w0)) / a0;
    b->a2 = (1.0 - alpha / A) / a0;
}

/* RBJ cookbook：低通 / 高通（Butterworth Q=0.707，母带分频用） */
static void biquad_lowpass(Biquad *b, double fs, double f0, double Q) {
    double w0 = 2.0 * 3.14159265358979 * f0 / fs;
    double cw = cos(w0), alpha = sin(w0) / (2.0 * Q);
    double a0 = 1.0 + alpha;
    b->b0 = ((1.0 - cw) / 2.0) / a0;
    b->b1 = (1.0 - cw) / a0;
    b->b2 = ((1.0 - cw) / 2.0) / a0;
    b->a1 = (-2.0 * cw) / a0;
    b->a2 = (1.0 - alpha) / a0;
}

static void biquad_highpass(Biquad *b, double fs, double f0, double Q) {
    double w0 = 2.0 * 3.14159265358979 * f0 / fs;
    double cw = cos(w0), alpha = sin(w0) / (2.0 * Q);
    double a0 = 1.0 + alpha;
    b->b0 = ((1.0 + cw) / 2.0) / a0;
    b->b1 = (-(1.0 + cw)) / a0;
    b->b2 = ((1.0 + cw) / 2.0) / a0;
    b->a1 = (-2.0 * cw) / a0;
    b->a2 = (1.0 - alpha) / a0;
}

/* 单个 biquad 处理一个样本 */
static inline double biquad_run(Biquad *b, double x) {
    double y = b->b0 * x + b->b1 * b->x1 + b->b2 * b->x2 - b->a1 * b->y1 - b->a2 * b->y2;
    b->x2 = b->x1; b->x1 = x;
    b->y2 = b->y1; b->y1 = y;
    return y;
}

/* 单段压缩增益：峰值包络（150ms 释放），超阈值按压缩比压，返回线性增益 */
static inline double master_comp_gain(double *env, double x, double th, double k) {
    double a = x < 0 ? -x : x;
    if (a > *env) *env = a;
    else *env *= g_mRel;
    if (*env <= th || *env < 1e-9) return 1.0;
    return pow(th / (*env), k);   /* k = 1 - 1/ratio */
}

/* 母带出口软限幅：0.94 以下原样，往上经 tanh 平滑压到 0.97 封顶（不硬切、不爆音） */
static inline double master_limit(double x) {
    double a = x < 0 ? -x : x;
    if (a <= 0.94) return x;
    double s = x < 0 ? -1.0 : 1.0;
    return s * (0.94 + 0.03 * tanh((a - 0.94) / 0.03));
}

/* 清空延迟状态（防止切换/跳转时的爆音伪影） */
static void eq_reset_state(void) {
    for (int b = 0; b < EQ_BANDS; b++)
        for (int c = 0; c < EQ_CH; c++)
            g_eq[b][c].x1 = g_eq[b][c].x2 = g_eq[b][c].y1 = g_eq[b][c].y2 = 0;
}

/* 用当前增益刷新全部系数 */
static void eq_refresh(void) {
    double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
    /* Q 随频段调整：低频更宽（Q 小）声音温暖，高频更窄（Q 大）声音细腻 */
    static const double QS[EQ_BANDS] = {0.55, 0.62, 0.70, 0.78, 0.85, 1.00, 1.10, 1.20, 1.30, 1.40};
    g_eqEnabled = 0;
    for (int b = 0; b < EQ_BANDS; b++) {
        if (g_eqGain[b] != 0) g_eqEnabled = 1;
        for (int c = 0; c < EQ_CH; c++)
            biquad_peaking(&g_eq[b][c], fs, EQ_FREQS[b], QS[b], g_eqGain[b]);
    }
}

/* 对一块 16bit 立体声样本做 10 段 EQ 级联滤波 + 淡入防爆音 + 声道平衡 + 音效 */
static void eq_process(short *buf, DWORD samples) {
    if (g_eqEnabled) {
        for (DWORD i = 0; i < samples; i++) {
            for (int c = 0; c < 2; c++) {
                double x = buf[i * 2 + c] / 32768.0;
                for (int b = 0; b < EQ_BANDS; b++) {
                    Biquad *q = &g_eq[b][c];
                    double yn = q->b0 * x + q->b1 * q->x1 + q->b2 * q->x2
                              - q->a1 * q->y1 - q->a2 * q->y2;
                    q->x2 = q->x1; q->x1 = x;
                    q->y2 = q->y1; q->y1 = yn;
                    x = yn;
                }
                double v = x * 32768.0;
                v = soft_clip(v / 32768.0) * 32768.0;   /* 软削波：大增益下不爆音 */
                if (v > 32767.0) v = 32767.0;
                if (v < -32768.0) v = -32768.0;
                buf[i * 2 + c] = (short)v;
            }
        }
    }
    /* 淡入防爆音：播放/跳转后前 40ms 线性淡入 */
    {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
        DWORD fadeFrames = (DWORD)(fs * 0.040);
        DWORD frameStart = g_ctx.pos / block;   /* 本块起始帧 */
        if (frameStart < fadeFrames) {
            for (DWORD i = 0; i < samples; i++) {
                double g = (double)(frameStart + i) / (double)fadeFrames;
                if (g > 1.0) g = 1.0;
                buf[i * 2]     = (short)(buf[i * 2]     * g);
                buf[i * 2 + 1] = (short)(buf[i * 2 + 1] * g);
            }
        }
    }
    /* 声道平衡（-100 全左 ~ +100 全右） */
    if (g_balance != 0 && g_ctx.fmt.nChannels >= 2) {
        double gl = (g_balance < 0) ? (100 + g_balance) / 100.0 : 1.0;
        double gr = (g_balance > 0) ? (100 - g_balance) / 100.0 : 1.0;
        for (DWORD i = 0; i < samples; i++) {
            buf[i * 2]     = (short)(buf[i * 2]     * gl);
            buf[i * 2 + 1] = (short)(buf[i * 2 + 1] * gr);
        }
    }
    /* 环绕/杜比：mid/side 展宽。side 先做高通（约 250Hz），
       只展宽中高频（低频保持 mono 防相位飘），杜比展宽更强并补一点 mid */
    if ((g_effect == 2 || g_effect == 6) && g_ctx.fmt.nChannels >= 2) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        double rc = 1.0 / (2.0 * 3.14159265358979 * 250.0);
        double alpha = fs * rc / (1.0 + fs * rc);
        double width = (g_effect == 6) ? 1.45 : 1.25;    /* 杜比更宽 */
        double midBoost = (g_effect == 6) ? 1.06 : 1.0;
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            double m = (l + r) * 0.5;
            double s = (l - r) * 0.5;
            /* 左右声道各一条一阶高通：y[n]=α(y[n-1]+x[n]-x[n-1]) */
            double shpL = alpha * (g_hpYoL + s - g_hpXiL);
            g_hpXiL = s; g_hpYoL = shpL;
            double shpR = alpha * (g_hpYoR + s - g_hpXiR);
            g_hpXiR = s; g_hpYoR = shpR;
            double nl = m * midBoost + shpL * width;
            double nr = m * midBoost - shpR * width;
            nl = soft_clip(nl); nr = soft_clip(nr);
            buf[i * 2] = (short)(nl * 32767.0);
            buf[i * 2 + 1] = (short)(nr * 32767.0);
        }
    }
    /* 人声增强：mid 保持、side 适度衰减（0.45 保留乐器空间，不干瘪），
       mid 轻微提升让主唱更贴耳 */
    if (g_effect == 4 && g_ctx.fmt.nChannels >= 2) {
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            double m = (l + r) * 0.5 * 1.08;
            double s = (l - r) * 0.5 * 0.45;
            double nl = m + s, nr = m - s;
            nl = soft_clip(nl); nr = soft_clip(nr);
            buf[i * 2] = (short)(nl * 32767.0);
            buf[i * 2 + 1] = (short)(nr * 32767.0);
        }
    }
    /* 混响：Schroeder 4 comb + 2 allpass，dry + wet*0.42（更润、更自然） */
    if (g_effect == 5 && g_revBufL && g_revBufR && g_ctx.fmt.nChannels >= 2) {
        double damp = 0.30;
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            int w = g_revIdx;
            double cl = 0, cr = 0;
            for (int k = 0; k < 4; k++) {
                cl += comb(g_revBufL, w, g_revD[k], g_revFB[k], damp,
                           &g_revDampL, l);
                cr += comb(g_revBufR, w, g_revD[k], g_revFB[k], damp,
                           &g_revDampR, r);
            }
            double wl = allpass(g_revBufL, w, g_revA1, 0.70, allpass(g_revBufL, w, g_revA2, 0.62, cl * 0.25));
            double wr = allpass(g_revBufR, w, g_revA1, 0.70, allpass(g_revBufR, w, g_revA2, 0.62, cr * 0.25));
            g_revIdx = (g_revIdx + 1) % REV_DELAY_MAX;
            double nl = soft_clip(l + wl * 0.42);
            double nr = soft_clip(r + wr * 0.42);
            buf[i * 2] = (short)(nl * 32767.0);
            buf[i * 2 + 1] = (short)(nr * 32767.0);
        }
    }
    /* 4.1.4 专业混响台：独立 Schroeder 通路，参数化模式/干湿比/预延迟/衰减/阻尼 */
    if (g_revOn && g_rev2BufL && g_rev2BufR && g_ctx.fmt.nChannels >= 2) {
        double damp = 0.10 + g_revDamp * 0.55;   /* 阻尼 0→0.10 明亮，1→0.65 高频快速吸收 */
        double wet = g_revWet;
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            int w = g_rev2Idx;
            /* 预延迟：湿声从延迟后的信号取，干声保持原样 */
            int pr = w - g_preDelay; if (pr < 0) pr += REV_DELAY_MAX;
            g_preL[w] = l; g_preR[w] = r;
            double dl = g_preL[pr], dr = g_preR[pr];
            double cl = 0, cr = 0;
            for (int k = 0; k < 4; k++) {
                cl += comb(g_rev2BufL, w, g_rev2D[k], g_rev2FB[k], damp,
                           &g_rev2DampL, dl);
                cr += comb(g_rev2BufR, w, g_rev2D[k], g_rev2FB[k], damp,
                           &g_rev2DampR, dr);
            }
            double wl = allpass(g_rev2BufL, w, g_rev2A1, 0.70, allpass(g_rev2BufL, w, g_rev2A2, 0.62, cl * 0.25));
            double wr = allpass(g_rev2BufR, w, g_rev2A1, 0.70, allpass(g_rev2BufR, w, g_rev2A2, 0.62, cr * 0.25));
            g_rev2Idx = (g_rev2Idx + 1) % REV_DELAY_MAX;
            double nl = soft_clip(l * (1.0 - wet) + wl * wet);
            double nr = soft_clip(r * (1.0 - wet) + wr * wet);
            buf[i * 2] = (short)(nl * 32767.0);
            buf[i * 2 + 1] = (short)(nr * 32767.0);
        }
    }
    /* 去伴奏/伴唱模式（7）：人声通常混在立体声正中间 → mid/side 分离后
       消掉 mid（人声主体），只留 side（伴奏乐器）。
       单声道素材（nChannels==1）无 side 信息，直接跳过不做处理。 */
    if (g_effect == 7 && g_ctx.fmt.nChannels >= 2) {
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            double s = (l - r) * 0.5;        /* side 声道 = 左右差 */
            double nl = s, nr = -s;          /* 左出 +side，右出 -side（声场还原） */
            nl = soft_clip(nl); nr = soft_clip(nr);
            buf[i * 2] = (short)(nl * 32767.0);
            buf[i * 2 + 1] = (short)(nr * 32767.0);
        }
    }
    /* 黑胶模拟（8）：轻饱和暖度 + 10kHz 高频滚降 + hiss 底噪 + rumble 转盘隆隆 + crackle 爆豆。
       四层合成出"老唱片"听感；噪声电平都很低，像真黑胶一样只做底色不抢主声。 */
    if (g_effect == 8) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        double aLP = 1.0 - exp(-2.0 * 3.14159265358979 * 10000.0 / fs);  /* 高频滚降 ~10kHz */
        double aRM = 1.0 - exp(-2.0 * 3.14159265358979 * 40.0 / fs);     /* rumble 低通 ~40Hz */
        double warm = 1.12;                 /* 饱和驱动 */
        double warmInv = 1.0 / tanh(warm);  /* 归一化：线性段增益≈1，不削整体响度 */
        double hiss = 0.0022;               /* 表面底噪（约 -53dBFS） */
        double rumble = 0.0030;             /* 转盘隆隆（约 -50dBFS） */
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            /* 1. 轻饱和（tanh 加奇次谐波 → 暖度） */
            l = tanh(l * warm) * warmInv;
            r = tanh(r * warm) * warmInv;
            /* 2. 高频滚降（一阶低通，黑胶高频天然衰减） */
            g_vn_lpL += aLP * (l - g_vn_lpL);
            g_vn_lpR += aLP * (r - g_vn_lpR);
            double ol = g_vn_lpL, or_ = g_vn_lpR;
            /* 3. hiss 表面底噪（左右独立噪声源，不贴 mono） */
            double nL = vinyl_rng(), nR = vinyl_rng();
            ol += hiss * nL;
            or_ += hiss * nR;
            /* 4. rumble 转盘低频隆隆（白噪 → 40Hz 低通） */
            g_vn_rmL += aRM * (nL * 0.5 - g_vn_rmL);
            g_vn_rmR += aRM * (nR * 0.5 - g_vn_rmR);
            ol += rumble * g_vn_rmL;
            or_ += rumble * g_vn_rmR;
            /* 5. crackle 爆豆：低概率触发 + 指数衰减短脉冲（平均 ~每秒 2~3 声） */
            if (g_vn_crackTimer <= 0) {
                if ((g_vn_rng & 0x3FFF) == 0) {   /* 概率 1/16384 ≈ 每秒 2.7 声 */
                    g_vn_crackEnv = 0.06 + 0.04 * (double)(g_vn_rng & 0xFF) / 255.0;
                    g_vn_crackTimer = 22050 / 30 + (int)(g_vn_rng & 0x3FFF);  /* 30~400ms 后下一声 */
                } else {
                    g_vn_crackTimer = 1 + (int)(g_vn_rng & 0x7FF);
                }
            } else {
                g_vn_crackTimer--;
            }
            if (g_vn_crackEnv > 0.0001) {
                ol += g_vn_crackEnv * vinyl_rng();
                or_ += g_vn_crackEnv * vinyl_rng() * 0.7;
                g_vn_crackEnv *= 0.92;      /* 指数衰减（~2ms 短促脉冲） */
            }
            ol = soft_clip(ol); or_ = soft_clip(or_);
            buf[i * 2] = (short)(ol * 32767.0);
            buf[i * 2 + 1] = (short)(or_ * 32767.0);
        }
    }
    /* 磁带模拟（9）：饱和更强（tanh drive 1.35）+ 12kHz 高频柔化 + 轻微 hiss。
       磁带机听感：暖、糊一点、底噪轻，无爆豆（那是黑胶专属）。 */
    if (g_effect == 9) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        double aLP = 1.0 - exp(-2.0 * 3.14159265358979 * 12000.0 / fs);  /* 高频柔化 ~12kHz */
        double drive = 1.35;
        double driveInv = 1.0 / tanh(drive);    /* 归一化：线性段增益≈1 */
        double hiss = 0.0015;                   /* 磁带底噪（约 -56dBFS） */
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            l = tanh(l * drive) * driveInv;
            r = tanh(r * drive) * driveInv;
            g_vn_lpL += aLP * (l - g_vn_lpL);
            g_vn_lpR += aLP * (r - g_vn_lpR);
            double ol = g_vn_lpL, or_ = g_vn_lpR;
            ol += hiss * vinyl_rng();
            or_ += hiss * vinyl_rng();
            ol = soft_clip(ol); or_ = soft_clip(or_);
            buf[i * 2] = (short)(ol * 32767.0);
            buf[i * 2 + 1] = (short)(or_ * 32767.0);
        }
    }
    /* 电子管模拟（10）：非对称饱和——正半周增益大、负半周小 → 产生偶次谐波，
       即"管味"（甜甜的二次谐波染色）。无噪声无滤波，保持清晰度。 */
    if (g_effect == 10) {
        double drive = 1.4;
        double norm = 1.0 / 0.85;   /* 归一化：非对称平均增益 ≈0.85，稍推一点管味增益 */
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            double vL = l * drive, vR = r * drive;
            double yL = (vL >= 0) ? tanh(vL) : tanh(vL * 0.7);
            double yR = (vR >= 0) ? tanh(vR) : tanh(vR * 0.7);
            yL *= norm; yR *= norm;
            yL = soft_clip(yL); yR = soft_clip(yR);
            buf[i * 2] = (short)(yL * 32767.0);
            buf[i * 2 + 1] = (short)(yR * 32767.0);
        }
    }
    /* HRTF 虚拟环绕（11）：Bauer crossfeed 双耳化 —— 对侧声道经 head shadow（2.8kHz 低通）
       与 ITD（0.6ms 耳间延迟）后交叉馈入本耳，再叠两条短早期反射（12/21ms），
       模拟"声音从扬声器/环境进入双耳"的传递函数，戴耳机听声场立刻变立体、有方向感。 */
    if (g_effect == 11 && g_ctx.fmt.nChannels >= 2) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        int itd = (int)(fs * 0.0006);
        if (itd < 1) itd = 1;
        int r1 = (int)(fs * 0.012);
        int r2 = (int)(fs * 0.021);
        if (r1 > 8191) r1 = 8191;
        if (r2 > 8191) r2 = 8191;
        double aHS = 1.0 - exp(-2.0 * 3.14159265358979 * 2800.0 / fs);  /* head shadow 2.8kHz */
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            g_hrtfHsL += aHS * (l - g_hrtfHsL);   /* head shadow 低通 */
            g_hrtfHsR += aHS * (r - g_hrtfHsR);
            g_hrtfBufL[g_hrtfIdx] = g_hrtfHsL;    /* 延迟线存低通后信号（读=低通+延迟） */
            g_hrtfBufR[g_hrtfIdx] = g_hrtfHsR;
            int iL = (g_hrtfIdx - itd + 8192) % 8192;  /* ITD 交叉点 */
            int i1 = (g_hrtfIdx - r1 + 8192) % 8192;
            int i2 = (g_hrtfIdx - r2 + 8192) % 8192;
            double ol = l * 0.95 + 0.30 * g_hrtfBufR[iL] + 0.16 * g_hrtfBufL[i1] + 0.07 * g_hrtfBufR[i2];
            double or_ = r * 0.95 + 0.30 * g_hrtfBufL[iL] + 0.16 * g_hrtfBufR[i1] + 0.07 * g_hrtfBufL[i2];
            g_hrtfIdx = (g_hrtfIdx + 1) % 8192;
            ol = soft_clip(ol); or_ = soft_clip(or_);
            buf[i * 2] = (short)(ol * 32767.0);
            buf[i * 2 + 1] = (short)(or_ * 32767.0);
        }
    }
    /* 臻境超解析（g_superRes）：DSP 加工型音质档。
       ① 高频重建：6kHz 高通取出上频段 → 平方生成 2 次谐波（频带翻倍，10k→20k）→
          12kHz 高通滤掉残余低频后叠回信号。用真实音乐内容生成谐波补 mp3 被砍的 16k+，
          不是凭空噪声，所以"像无损"而不是"刺耳"。
       ② 瞬态恢复：快包络（2ms）与慢包络（20ms）之差即瞬态量，鼓点/弦乐棱角重新立起来。
       ③ 空气感：10kHz 高通分少量叠回，提升"通透度"。 */
    if (g_superRes && g_ctx.fmt.nChannels >= 2) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        if (fs != g_srFs) {   /* 采样率变化：重算一阶高通系数并清滤波状态 */
            double rc1 = 1.0 / (2.0 * 3.14159265358979 * 6000.0);
            double rc2 = 1.0 / (2.0 * 3.14159265358979 * 12000.0);
            double rc3 = 1.0 / (2.0 * 3.14159265358979 * 10000.0);
            g_srA1 = fs * rc1 / (1.0 + fs * rc1);
            g_srA2 = fs * rc2 / (1.0 + fs * rc2);
            g_srA3 = fs * rc3 / (1.0 + fs * rc3);
            g_srFastDecay = exp(-1.0 / (fs * 0.002));
            g_srSlowAtt = 1.0 - exp(-1.0 / (fs * 0.020));
            for (int c = 0; c < 2; c++) {
                g_srX1[c] = g_srY1[c] = g_srX2[c] = g_srY2[c] = g_srX3[c] = g_srY3[c] = 0.0;
                g_srEnvFast[c] = g_srEnvSlow[c] = 0.0;
            }
            g_srFs = fs;
        }
        for (DWORD i = 0; i < samples; i++) {
            for (int c = 0; c < 2; c++) {
                double x = buf[i * 2 + c] / 32768.0;
                /* 6kHz 一阶高通：y[n]=α(y[n-1]+x[n]-x[n-1]) */
                double h1 = g_srA1 * (g_srY1[c] + x - g_srX1[c]);
                g_srX1[c] = x; g_srY1[c] = h1;
                /* 平方 → 2 次谐波（DC 用 12kHz 高通滤掉） */
                double h2 = h1 * h1;
                double hh = g_srA2 * (g_srY2[c] + h2 - g_srX2[c]);
                g_srX2[c] = h2; g_srY2[c] = hh;
                /* 10kHz 高通 → 空气感 */
                double air = g_srA3 * (g_srY3[c] + x - g_srX3[c]);
                g_srX3[c] = x; g_srY3[c] = air;
                /* 快/慢双包络：差值 = 瞬态量 */
                double env = x >= 0 ? x : -x;
                if (env > g_srEnvFast[c]) g_srEnvFast[c] = env;
                else g_srEnvFast[c] *= g_srFastDecay;
                g_srEnvSlow[c] += (env - g_srEnvSlow[c]) * g_srSlowAtt;
                double tr = g_srEnvFast[c] - g_srEnvSlow[c];
                if (tr < 0.0) tr = 0.0;
                if (tr > 0.30) tr = 0.30;
                double gain = 1.0 + tr * 1.2;                 /* 瞬态处最多 +36% */
                double y = x * gain + hh * 7.0 + air * 0.10;  /* 谐波激励 + 空气感 */
                y = soft_clip(y);
                if (y > 1.0) y = 1.0;
                if (y < -1.0) y = -1.0;
                buf[i * 2 + c] = (short)(y * 32767.0);
            }
        }
    }
    /* 实时母带总线（g_masterOn）：每首歌播放时轻量过一遍「一键母带」链路 ——
       三路分频（<200Hz 低频段、200~4k 中频段、>4k 高频段）各自压缩 + M/S 声场轻微加宽 + 软限幅。
       串联在 EQ/音效/超解析之后，作为输出前最后一级；bit-perfect 直通时 eq_process 整体跳过。 */
    if (g_masterOn && g_ctx.fmt.nChannels >= 2) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        if (fs != g_mFs) {   /* 采样率变化：重算分频系数并清状态 */
            biquad_lowpass(&g_mLowL, fs, 200.0, 0.707);
            biquad_lowpass(&g_mLowR, fs, 200.0, 0.707);
            biquad_highpass(&g_mHighL, fs, 4000.0, 0.707);
            biquad_highpass(&g_mHighR, fs, 4000.0, 0.707);
            g_mLowL.x1 = g_mLowL.x2 = g_mLowL.y1 = g_mLowL.y2 = 0.0;
            g_mLowR.x1 = g_mLowR.x2 = g_mLowR.y1 = g_mLowR.y2 = 0.0;
            g_mHighL.x1 = g_mHighL.x2 = g_mHighL.y1 = g_mHighL.y2 = 0.0;
            g_mHighR.x1 = g_mHighR.x2 = g_mHighR.y1 = g_mHighR.y2 = 0.0;
            biquad_highpass(&g_mHarmL, fs, 8000.0, 0.707);   /* 中国风档：泛音激励滤芯 */
            biquad_highpass(&g_mHarmR, fs, 8000.0, 0.707);
            g_mHarmL.x1 = g_mHarmL.x2 = g_mHarmL.y1 = g_mHarmL.y2 = 0.0;
            g_mHarmR.x1 = g_mHarmR.x2 = g_mHarmR.y1 = g_mHarmR.y2 = 0.0;
            g_mRel = exp(-1.0 / (fs * 0.150));   /* 150ms 释放 */
            for (int c = 0; c < 2; c++) g_mEnvLow[c] = g_mEnvMid[c] = g_mEnvHigh[c] = 0.0;
            g_mFs = fs;
        }
        int lv = g_masterOn > 4 ? 4 : g_masterOn;
        double thM = pow(10.0, M_THRESH_DB[lv] / 20.0);        /* 中频段阈值 */
        double thL = thM * 0.1259;                             /* 低频段参考电平天然低约 18dB */
        double thH = thM * 0.3981;                             /* 高频段低约 8dB */
        double kExp = 1.0 - 1.0 / M_RATIO[lv];
        double width = M_WIDTH[lv];
        double pre = pow(10.0, M_MAKEUP_DB[lv] / 20.0);        /* 进链路前抬响度 */
        double gLo = pow(10.0, M_LOW_DB[lv] / 20.0);           /* 低频段补偿（厚度） */
        double gMd = pow(10.0, M_MID_DB[lv] / 20.0);
        double gHi = pow(10.0, M_HIGH_DB[lv] / 20.0);
        double harmGain = M_HARM_GAIN[lv];                     /* 中国风档 >0：泛音激励 */
        for (DWORD i = 0; i < samples; i++) {
            double l = buf[i * 2] / 32768.0;
            double r = buf[i * 2 + 1] / 32768.0;
            /* M/S 声场加宽：只放 side，不动 mid（音量不变，只变"宽度"） */
            double ms = (l + r) * 0.5;
            double sd = (l - r) * 0.5 * width;
            double L = (ms + sd) * pre, R = (ms - sd) * pre;
            /* 三路分频 */
            double loL = biquad_run(&g_mLowL, L),  hiL = biquad_run(&g_mHighL, L);
            double loR = biquad_run(&g_mLowR, R),  hiR = biquad_run(&g_mHighR, R);
            double mdL = L - loL - hiL, mdR = R - loR - hiR;
            /* 每段独立压缩（低频段压得更实 = 更"沉"，高频段轻压 = 齿音收住） */
            double gl = master_comp_gain(&g_mEnvLow[0],  loL > loR ? loL : loR, thL, kExp);
            double gm = master_comp_gain(&g_mEnvMid[0],  mdL > mdR ? mdL : mdR, thM, kExp * 0.85);
            double gh = master_comp_gain(&g_mEnvHigh[0], hiL > hiR ? hiL : hiR, thH, kExp * 0.60);
            /* 中国风档：高频段平方生成 2 次谐波（8k 高通去低次）→ 古筝"脆"、笛子"透"，不是均匀提亮 */
            double hxL = 0.0, hxR = 0.0;
            if (harmGain > 0.0) {
                hxL = biquad_run(&g_mHarmL, hiL * hiL) * harmGain;
                hxR = biquad_run(&g_mHarmR, hiR * hiR) * harmGain;
            }
            double yL = (loL * gl * gLo + mdL * gm * gMd + hiL * gh * gHi + hxL);
            double yR = (loR * gl * gLo + mdR * gm * gMd + hiR * gh * gHi + hxR);
            yL = master_limit(yL); yR = master_limit(yR);
            buf[i * 2] = (short)(yL * 32767.0);
            buf[i * 2 + 1] = (short)(yR * 32767.0);
        }
    }
}

/* ---------- 内部工具 ---------- */

/* JNI 字符串(UTF-8) → 宽字符路径，供 CreateFileW 使用（支持中文路径） */
static wchar_t *jstring_to_wide(JNIEnv *env, jstring js) {
    const char *utf8 = (*env)->GetStringUTFChars(env, js, NULL);
    if (!utf8) return NULL;
    int len = MultiByteToWideChar(CP_UTF8, 0, utf8, -1, NULL, 0);
    wchar_t *w = (wchar_t *)calloc(len, sizeof(wchar_t));
    if (w) MultiByteToWideChar(CP_UTF8, 0, utf8, -1, w, len);
    (*env)->ReleaseStringUTFChars(env, js, utf8);
    return w;
}

/* 读取整个文件到内存 */
static BYTE *read_file(const wchar_t *path, DWORD *outSize) {
    HANDLE h = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ, NULL,
                           OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (h == INVALID_HANDLE_VALUE) return NULL;
    LARGE_INTEGER sz;
    if (!GetFileSizeEx(h, &sz) || sz.HighPart != 0 || sz.QuadPart == 0) {
        CloseHandle(h);
        return NULL;
    }
    DWORD size = (DWORD)sz.QuadPart;
    BYTE *buf = (BYTE *)malloc(size);
    if (!buf) { CloseHandle(h); return NULL; }
    DWORD read = 0, total = 0;
    while (total < size) {
        if (!ReadFile(h, buf + total, size - total, &read, NULL)) break;
        total += read;
        if (read == 0) break;
    }
    CloseHandle(h);
    *outSize = total;
    return buf;
}

/* 解析 RIFF/WAV，提取 fmt 与 data chunk */
static BOOL parse_wav(BYTE *buf, DWORD size, WAVEFORMATEX *fmt, BYTE **pcm, DWORD *pcmSize) {
    if (size < 12 || memcmp(buf, "RIFF", 4) || memcmp(buf + 8, "WAVE", 4)) return FALSE;
    DWORD off = 12;
    while (off + 8 <= size) {
        char id[5] = {0};
        memcpy(id, buf + off, 4);
        DWORD chunkSize = *(DWORD *)(buf + off + 4);
        if (chunkSize > size - off - 8) return FALSE;   /* 保护越界 */
        if (!memcmp(id, "fmt ", 4) && chunkSize >= 16) {
            BYTE *f = buf + off + 8;
            fmt->wFormatTag      = *(WORD *)(f + 0);
            fmt->nChannels       = *(WORD *)(f + 2);
            fmt->nSamplesPerSec  = *(DWORD *)(f + 4);
            fmt->nAvgBytesPerSec = *(DWORD *)(f + 8);
            fmt->nBlockAlign     = *(WORD *)(f + 12);
            fmt->wBitsPerSample  = *(WORD *)(f + 14);
            fmt->cbSize = 0;
        } else if (!memcmp(id, "data", 4)) {
            *pcm = buf + off + 8;
            *pcmSize = chunkSize;
        }
        off += 8 + chunkSize + (chunkSize & 1);   /* chunk 按 2 字节对齐 */
    }
    /* 仅接受 16bit PCM：eq_process / fill_buffer / 频谱全部按 short* 解析样本。
       8/24/32bit PCM 与 32bit float 若放行会被当成 16bit 解读 → 爆音/噪声。
       （应用侧 transcode.py 用 -sample_fmt s16、vocal_split.py 用 PCM_16，自产 WAV 均为 16bit，不受影响。） */
    return fmt->wFormatTag == WAVE_FORMAT_PCM
           && fmt->wBitsPerSample == 16
           && *pcm != NULL && *pcmSize > 0;
}

/* 填充并提交一个环形缓冲（返回 0 成功，-1 失败）。slot 必须已置 ringBusy=1 */
static int fill_buffer(HWAVEOUT hwo, WAVEHDR *hdr, int slot) {
    DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
    DWORD chunk = g_ctx.dataSize - g_ctx.pos;
    if (chunk > BUF_SIZE) chunk = BUF_SIZE;
    memcpy(g_ctx.ring[slot], g_ctx.data + g_ctx.pos, chunk);   /* 从原始数据拷贝，避免 EQ 叠加 */
    eq_process((short *)g_ctx.ring[slot], chunk / block);
    memset(hdr, 0, sizeof(WAVEHDR));
    hdr->lpData = (LPSTR)g_ctx.ring[slot];
    hdr->dwBufferLength = chunk;
    g_ctx.pos += chunk;
    g_ctx.ringEnd[slot] = g_ctx.pos;          /* 记录本槽末尾位置（频谱定位用） */
    hdr->dwUser = (DWORD_PTR)slot;            /* 槽索引，回调据此释放 */
    hdr->dwFlags = 0;
    MMRESULT mr = waveOutPrepareHeader(hwo, hdr, sizeof(WAVEHDR));
    if (mr != MMSYSERR_NOERROR) return -1;
    mr = waveOutWrite(hwo, hdr, sizeof(WAVEHDR));
    if (mr != MMSYSERR_NOERROR) {
        /* submit failed: must unprepare or the header stays prepared (leak) */
        waveOutUnprepareHeader(hwo, hdr, sizeof(WAVEHDR));
        return -1;
    }
    InterlockedIncrement((volatile LONG *)&g_ctx.pendingBuffers);
    return 0;
}

/* ---------- waveOut 回调：一个缓冲播完时填充下一块 ---------- */
static void CALLBACK waveOutProc(HWAVEOUT hwo, UINT uMsg, DWORD_PTR inst,
                                 DWORD_PTR dwParam1, DWORD_PTR dwParam2) {
    (void)inst; (void)dwParam2;
    if (uMsg != WOM_DONE) return;
    if (g_ctx.closing) return;                       /* 正在停止，丢弃回调 */
    WAVEHDR *done = (WAVEHDR *)dwParam1;
    int slot = (int)done->dwUser;
    if (slot < 0 || slot >= MAX_BUFFERS) return;
    InterlockedExchange((volatile LONG *)&g_ctx.playedPos, (LONG)g_ctx.ringEnd[slot]);  /* 实际播放位置 */
    InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[slot], 0);                     /* 释放槽 */
    InterlockedDecrement((volatile LONG *)&g_ctx.pendingBuffers);

    if (g_ctx.pos < g_ctx.dataSize) {                /* 还有数据：找空闲槽继续填 */
        int ns = -1;
        for (int k = 0; k < MAX_BUFFERS; k++) {
            if (InterlockedCompareExchange((volatile LONG *)&g_ctx.ringBusy[k], 1, 0) == 0) { ns = k; break; }
        }
        if (ns >= 0) {
            waveOutUnprepareHeader(hwo, done, sizeof(WAVEHDR));   /* 先解除准备再复用 */
            if (fill_buffer(hwo, done, ns) != 0) {   /* 写失败回滚 */
                InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[ns], 0);
                InterlockedDecrement((volatile LONG *)&g_ctx.pendingBuffers);
            }
        }
    } else if (g_ctx.pendingBuffers == 0) {
        diag_log("waveOut 自然结束 STOPPED pos=%u dataSize=%u", g_ctx.pos, g_ctx.dataSize);
        InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_STOPPED); /* 自然播完 */
    }
}

/* ---------- 频谱分析（FFT） ---------- */
#define SPECTRUM_N    1024         /* FFT 点数 */
#define SPECTRUM_BANDS 16          /* 默认频段数 */
#define SPECTRUM_MAX   64

/* 原地 radix-2 FFT（复数交错实部/虚部数组） */
static void fft_radix2(double *re, double *im, int n) {
    for (int i = 1, j = 0; i < n; i++) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            double t = re[i]; re[i] = re[j]; re[j] = t;
            t = im[i]; im[i] = im[j]; im[j] = t;
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        double ang = -2.0 * 3.14159265358979 / len;
        double wr = cos(ang), wi = sin(ang);
        for (int i = 0; i < n; i += len) {
            double cr = 1.0, ci = 0.0;
            for (int k = 0; k < len / 2; k++) {
                double ur = re[i + k], ui = im[i + k];
                double vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci;
                double vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr;
                re[i + k] = ur + vr; im[i + k] = ui + vi;
                re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi;
                double nc = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nc;
            }
        }
    }
}

/* 返回 0.0~1.0 的 bands 个频段能量（log 频段分布，播放中才有数据） */
JNIEXPORT jfloatArray JNICALL Java_audio_player_AudioEngine_getSpectrum(JNIEnv *env, jclass cls, jint bands) {
    (void)cls;
    if (bands < 1) bands = 8;
    if (bands > SPECTRUM_MAX) bands = SPECTRUM_MAX;
    jfloatArray out = (*env)->NewFloatArray(env, bands);
    if (!out) return NULL;
    float *arr = (*env)->GetFloatArrayElements(env, out, NULL);
    for (int b = 0; b < bands; b++) arr[b] = 0.0f;

    if (g_ctx.data == NULL || g_ctx.dataSize == 0 || g_ctx.state != STATE_PLAYING ||
        (!g_ctx.hwo && !g_ctx.wcl)) {
        (*env)->ReleaseFloatArrayElements(env, out, arr, 0);
        return out;
    }
    DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
    DWORD channels = g_ctx.fmt.nChannels ? g_ctx.fmt.nChannels : 2;
    if (channels > 2) channels = 2;
    DWORD totalFrames = g_ctx.dataSize / block;
    DWORD framePos = g_ctx.playedPos / block;        /* 当前实际播放到的帧 */
    if (framePos > totalFrames) framePos = totalFrames;
    DWORD start = (framePos >= (DWORD)SPECTRUM_N) ? framePos - SPECTRUM_N : 0;
    DWORD avail = framePos - start;

/* FFT scratch reused across calls: getSpectrum fires every ~33ms; static buffers
   avoid a calloc/free pair each tick. Called from a single EDT timer thread. */
static double s_re[SPECTRUM_N];
static double s_im[SPECTRUM_N];

    double *re = s_re;
    double *im = s_im;
    memset(re, 0, sizeof(s_re));
    memset(im, 0, sizeof(s_im));
    short *pcm = (short *)g_ctx.data;
    for (DWORD i = 0; i < avail; i++) {
        double v = 0.0;
        for (DWORD c = 0; c < channels; c++)
            v += (double)pcm[(start + i) * block / 2 + c];
        v /= (double)channels;
        double h = 0.5 - 0.5 * cos(2.0 * 3.14159265358979 * i / (SPECTRUM_N - 1));  /* Hann 窗 */
        re[i] = v * h;
    }
    fft_radix2(re, im, SPECTRUM_N);

    double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
    double fLow = 60.0, fHigh = fs / 2.0;
    double lf = log(fLow), lh = log(fHigh);
    for (int b = 0; b < bands; b++) {
        double f1 = exp(lf + (lh - lf) * b / bands);
        double f2 = exp(lf + (lh - lf) * (b + 1) / bands);
        int k1 = (int)(f1 * SPECTRUM_N / fs); if (k1 < 1) k1 = 1;
        int k2 = (int)(f2 * SPECTRUM_N / fs); if (k2 > SPECTRUM_N / 2) k2 = SPECTRUM_N / 2;
        double e = 0.0;
        for (int k = k1; k <= k2; k++)
            e += sqrt(re[k] * re[k] + im[k] * im[k]);
        double avg = e / (double)(k2 - k1 + 1);
            double v = avg / 32768.0 * 10.0;
        if (v > 1.0) v = 1.0;
        arr[b] = (float)v;
    }
    /* re/im are static reused buffers; no free */
    (*env)->ReleaseFloatArrayElements(env, out, arr, 0);
    return out;
}

/* 零分配版频谱：把 bands 个能量填进调用方传入的 out 数组（Java 侧预分配），不再 NewFloatArray。
   调用方保证 out.length >= bands。 */
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_getSpectrumInto(JNIEnv *env, jclass cls, jfloatArray out, jint bands) {
    (void)cls;
    if (bands < 1) bands = 8;
    if (bands > SPECTRUM_MAX) bands = SPECTRUM_MAX;
    jfloat *arr = (*env)->GetFloatArrayElements(env, out, NULL);
    for (int b = 0; b < bands; b++) arr[b] = 0.0f;
    if (g_ctx.data == NULL || g_ctx.dataSize == 0 || g_ctx.state != STATE_PLAYING ||
        (!g_ctx.hwo && !g_ctx.wcl)) {
        (*env)->ReleaseFloatArrayElements(env, out, arr, 0);
        return;
    }
    DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
    DWORD channels = g_ctx.fmt.nChannels ? g_ctx.fmt.nChannels : 2;
    if (channels > 2) channels = 2;
    DWORD totalFrames = g_ctx.dataSize / block;
    DWORD framePos = g_ctx.playedPos / block;
    if (framePos > totalFrames) framePos = totalFrames;
    DWORD start = (framePos >= (DWORD)SPECTRUM_N) ? framePos - SPECTRUM_N : 0;
    DWORD avail = framePos - start;
    static double buf_re[SPECTRUM_N], buf_im[SPECTRUM_N];
    double *re = buf_re, *im = buf_im;
    memset(re, 0, sizeof(buf_re));
    memset(im, 0, sizeof(buf_im));
    short *pcm = (short *)g_ctx.data;
    for (DWORD i = 0; i < avail; i++) {
        double v = 0.0;
        for (DWORD c = 0; c < channels; c++) v += (double)pcm[(start + i) * block / 2 + c];
        v /= (double)channels;
        double h = 0.5 - 0.5 * cos(2.0 * 3.14159265358979 * i / (SPECTRUM_N - 1));
        re[i] = v * h;
    }
    fft_radix2(re, im, SPECTRUM_N);
    double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
    double lf = log(60.0), lh = log(fs / 2.0);
    for (int b = 0; b < bands; b++) {
        double f1 = exp(lf + (lh - lf) * b / bands);
        double f2 = exp(lf + (lh - lf) * (b + 1) / bands);
        int k1 = (int)(f1 * SPECTRUM_N / fs); if (k1 < 1) k1 = 1;
        int k2 = (int)(f2 * SPECTRUM_N / fs); if (k2 > SPECTRUM_N / 2) k2 = SPECTRUM_N / 2;
        double e = 0.0;
        for (int k = k1; k <= k2; k++) e += sqrt(re[k] * re[k] + im[k] * im[k]);
        double v = e / (double)(k2 - k1 + 1) / 32768.0 * 10.0;
        if (v > 1.0) v = 1.0;
        arr[b] = (float)v;
    }
    (*env)->ReleaseFloatArrayElements(env, out, arr, 0);
}

/* ---------- JNI 导出（Java 包 audio.player，类 AudioEngine） ---------- */

JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_play(JNIEnv *env, jclass cls, jstring path) {
    (void)cls;
    if (g_ctx.state != STATE_STOPPED) {              /* 先停掉当前播放 */
        g_ctx.closing = TRUE;
        wasapi_stop();                                /* 停并释放 WASAPI 后端 */
        if (g_ctx.hwo) { waveOutReset(g_ctx.hwo); waveOutClose(g_ctx.hwo); g_ctx.hwo = NULL; }
        if (g_ctx.data) { free(g_ctx.data); g_ctx.data = NULL; }
        g_ctx.closing = FALSE;
        g_ctx.pos = 0; g_ctx.pendingBuffers = 0;
        for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
        InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_STOPPED);
    }
    memset(&g_ctx.fmt, 0, sizeof(g_ctx.fmt));

    wchar_t *wpath = jstring_to_wide(env, path);
    if (!wpath) return -1;

    /* 根据扩展名选择解码器 */
    size_t wlen = wcslen(wpath);
    int isMp3 = (wlen >= 4 && _wcsicmp(wpath + wlen - 4, L".mp3") == 0);
    int isFlac = (wlen >= 5 && _wcsicmp(wpath + wlen - 5, L".flac") == 0);

    BYTE *pcm = NULL; DWORD pcmSize = 0;
    BYTE *file = NULL;

    if (isMp3) {
        /* MP3：dr_mp3 整块解码成 s16 PCM */
        DWORD fsz = 0; BYTE *fdata = read_file(wpath, &fsz);
        if (!fdata) { free(wpath); return -2; }
        drmp3 mp3;
        if (!drmp3_init_memory(&mp3, fdata, fsz, NULL)) {
            free(fdata); free(wpath); return -3;
        }
        drmp3_uint64 totalFrames = drmp3_get_pcm_frame_count(&mp3);
        int ch = mp3.channels, sr = mp3.sampleRate;
        pcmSize = (DWORD)(totalFrames * ch * sizeof(drmp3_int16));
        pcm = (BYTE *)malloc(pcmSize);
        drmp3_read_pcm_frames_s16(&mp3, totalFrames, (drmp3_int16 *)pcm);
        drmp3_uninit(&mp3);
        free(fdata);
        g_ctx.fmt.wFormatTag = 1;
        g_ctx.fmt.nChannels = (WORD)ch;
        g_ctx.fmt.nSamplesPerSec = (DWORD)sr;
        g_ctx.fmt.wBitsPerSample = 16;
        g_ctx.fmt.nBlockAlign = (WORD)(ch * 2);
        g_ctx.fmt.nAvgBytesPerSec = (DWORD)(sr * ch * 2);
        g_ctx.data = pcm;
        g_ctx.dataSize = pcmSize;
    } else if (isFlac) {
        /* FLAC：dr_flac 整块解码成 s16 PCM */
        DWORD fsz = 0; BYTE *fdata = read_file(wpath, &fsz);
        if (!fdata) { free(wpath); return -2; }
        drflac *flac = drflac_open_memory((const drflac_uint8 *)fdata, fsz, NULL);
        if (!flac) { free(fdata); free(wpath); return -3; }
        drflac_uint64 totalFrames = flac->totalPCMFrameCount;
        int ch = flac->channels, sr = flac->sampleRate;
        pcmSize = (DWORD)(totalFrames * ch * sizeof(drflac_int16));
        pcm = (BYTE *)malloc(pcmSize);
        drflac_read_pcm_frames_s16(flac, totalFrames, (drflac_int16 *)pcm);
        drflac_close(flac);
        free(fdata);
        g_ctx.fmt.wFormatTag = 1;
        g_ctx.fmt.nChannels = (WORD)ch;
        g_ctx.fmt.nSamplesPerSec = (DWORD)sr;
        g_ctx.fmt.wBitsPerSample = 16;
        g_ctx.fmt.nBlockAlign = (WORD)(ch * 2);
        g_ctx.fmt.nAvgBytesPerSec = (DWORD)(sr * ch * 2);
        g_ctx.data = pcm;
        g_ctx.dataSize = pcmSize;
    } else {
        /* WAV：现有 parse_wav 路径 */
        DWORD fileSize = 0;
        file = read_file(wpath, &fileSize);
        if (!file) { free(wpath); return -2; }
        if (!parse_wav(file, fileSize, &g_ctx.fmt, &pcm, &pcmSize)) {
            free(file); free(wpath); return -3;
        }
        if (pcm != file) memmove(file, pcm, pcmSize);
        BYTE *shrunk = (BYTE *)realloc(file, pcmSize);
        g_ctx.data = shrunk ? shrunk : file;
        g_ctx.dataSize = pcmSize;
    }
    free(wpath);
    g_ctx.pos = 0;
    g_ctx.playedPos = 0;
    g_ctx.pendingBuffers = 0;
    for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
    g_ctx.bytesPerSec = g_ctx.fmt.nAvgBytesPerSec ? g_ctx.fmt.nAvgBytesPerSec : 44100 * 2 * 2;
    eq_refresh();          /* 按当前增益刷新系数 */
    eq_reset_state();      /* 清空滤波延迟 */
    reverb_init(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0);  /* 清空混响延迟线 */
    if (g_revOn) rev2_setup(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0);  /* 新混响通路同步重置 */

    /* ---- WASAPI 优先：初始化失败自动回退 waveOut ---- */
    g_ctx.wSrcPos = 0.0;   /* 新歌从 0 开始 */
    g_ctx.wsolaSrcPos = 0.0;   /* WSOLA 源端位置重置 */
    g_ctx.wsolaInit = 0;
    g_ctx.backend = 0;
    if (wasapi_start() == 0) {
        InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PLAYING);
        diag_log("play OK backend=1(WASAPI) dataSize=%u fs=%lu ch=%u", g_ctx.dataSize,
                 g_ctx.fmt.nSamplesPerSec, g_ctx.fmt.nChannels);
        return 0;
    }
    diag_log("play WASAPI失败, 回退waveOut dataSize=%u fs=%lu", g_ctx.dataSize,
             g_ctx.fmt.nSamplesPerSec);

    MMRESULT mr = open_best_output(&g_ctx.hwo, &g_ctx.fmt);
    if (mr != MMSYSERR_NOERROR) {
        free(g_ctx.data); g_ctx.data = NULL;
        g_ctx.hwo = NULL;
        return -5;                                   /* 声卡打开失败 */
    }
    if (g_ctx.volume > 0) {                          /* 应用当前音量 */
        WORD v = (WORD)(g_ctx.volume * 0xFFFF / 100);
        waveOutSetVolume(g_ctx.hwo, MAKELONG(v, v));
    }
    /* 初始提交所有缓冲（环形池） */
    for (int i = 0; i < MAX_BUFFERS && g_ctx.pos < g_ctx.dataSize; i++) {
        InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 1);
        if (fill_buffer(g_ctx.hwo, &g_ctx.hdr[i], i) != 0) {
            InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 0);
            break;
        }
    }
    InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PLAYING);
    diag_log("play OK backend=0(waveOut) dataSize=%u fs=%lu ch=%u", g_ctx.dataSize,
             g_ctx.fmt.nSamplesPerSec, g_ctx.fmt.nChannels);
    return 0;
}

JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_stop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_ctx.backend == 1) {
        wasapi_stop();
        if (g_ctx.data) { free(g_ctx.data); g_ctx.data = NULL; }
        g_ctx.pos = 0; g_ctx.playedPos = 0; g_ctx.wSrcPos = 0.0;
        InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_STOPPED);
        return 0;
    }
    if (g_ctx.hwo) {
        g_ctx.closing = TRUE;
        waveOutReset(g_ctx.hwo);
        waveOutClose(g_ctx.hwo);
        g_ctx.hwo = NULL;
        g_ctx.closing = FALSE;
    }
    if (g_ctx.data) { free(g_ctx.data); g_ctx.data = NULL; }
    for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
    g_ctx.pos = 0; g_ctx.playedPos = 0; g_ctx.pendingBuffers = 0;
    InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_STOPPED);
    return 0;
}

JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_pause(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_ctx.backend == 1 && g_ctx.wcl) {
        if (g_ctx.state == STATE_PLAYING) {
            g_ctx.wcl->lpVtbl->Stop(g_ctx.wcl);
            InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PAUSED);
        }
        return 0;
    }
    if (g_ctx.state == STATE_PLAYING && g_ctx.hwo) {
        waveOutPause(g_ctx.hwo);
        InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PAUSED);
    }
    return 0;
}

JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_resume(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_ctx.backend == 1 && g_ctx.wcl) {
        if (g_ctx.state == STATE_PAUSED) {
            g_ctx.wcl->lpVtbl->Start(g_ctx.wcl);
            InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PLAYING);
        }
        return 0;
    }
    if (g_ctx.state == STATE_PAUSED && g_ctx.hwo) {
        waveOutRestart(g_ctx.hwo);
        InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PLAYING);
    }
    return 0;
}

JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setVolume(JNIEnv *env, jclass cls, jint vol) {
    (void)env; (void)cls;
    if (vol < 0) vol = 0;
    if (vol > 100) vol = 100;
    InterlockedExchange((volatile LONG *)&g_volEverSet, 1);
    InterlockedExchange((volatile LONG *)&g_ctx.volume, vol);
    if (g_ctx.backend == 1) {
        InterlockedExchange((volatile LONG *)&g_ctx.wVol, vol);   /* 线程内做数字增益 */
        return;
    }
    if (g_ctx.hwo) {
        WORD v = (WORD)(vol * 0xFFFF / 100);
        waveOutSetVolume(g_ctx.hwo, MAKELONG(v, v));
    }
}

/* 变调：已回退到 ffmpeg 离线转码，此 JNI 保留为空操作（兼容 Java 桥）。 */
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setPitch(JNIEnv *env, jclass cls, jint semitones) {
    (void)env; (void)cls; (void)semitones;
    /* 不再实时改 wPitchRatio，保持原调直通；变调由 Java 侧 ffmpeg 后台异步生成 */
    diag_log("setPitch(%d) -> 回退离线转码，实时变调禁用", semitones);
}

/* HiFi bit-perfect 直通：跳过 EQ/混响/音效管线，源码直出 */
static int g_bitPerfect = 0;
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setBitPerfect(JNIEnv *env, jclass cls, jint on) {
    (void)env; (void)cls;
    g_bitPerfect = on ? 1 : 0;
    diag_log("setBitPerfect(%d)", g_bitPerfect);
}

JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_getState(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jint)g_ctx.state;
}

/* ---------- 输出设备看门狗（蓝牙/默认设备切换自动恢复） ----------
 * 场景：播放中用户连接蓝牙耳机 → Windows 切换默认输出设备，
 * 已打开的 waveOut 句柄输出挂起（WOM_DONE 回调停止 → playedPos 不再前进）。
 * 检测：播放状态下位置连续约 2 秒无推进 → 关闭旧输出并重开当前默认设备，从当前进度续播。 */

/* 选择最优输出设备：跳过"Hands-Free/免提"低质量通话通道，
 * 优先"Stereo/立体声"蓝牙设备，其次扬声器，最后 WAVE_MAPPER。
 * 返回 0..num-1 设备号，失败返回 -1（调用方回退 WAVE_MAPPER）。 */
static int pick_best_output(void) {
    UINT n = waveOutGetNumDevs();
    if (n == 0) return -1;
    int best = -1, fallback = -1;
    for (UINT i = 0; i < n; i++) {
        /* 显式取宽字符设备名：UNICODE 构建下 szPname 是 WCHAR[32]，
           之前误用 ANSI strstr 匹配宽字节，导致蓝牙/立体声选择逻辑实际失效。 */
        WAVEOUTCAPSW capsw;
        MMRESULT mr = waveOutGetDevCapsW(i, &capsw, sizeof(capsw));
        if (mr != MMSYSERR_NOERROR) continue;
        const WCHAR *name = capsw.szPname;
        /* 免提通话通道：必弃（8kHz 电话音质 + 大延迟） */
        if (wcsstr(name, L"Hands-Free") || wcsstr(name, L"免提") ||
            wcsstr(name, L"Hands Free") || wcsstr(name, L"HF")) continue;
        if (fallback < 0) fallback = (int)i;              /* 第一个非免提设备作保底 */
        if (wcsstr(name, L"Stereo") || wcsstr(name, L"立体声") ||
            wcsstr(name, L"A2DP") || wcsstr(name, L"蓝牙")) {
            best = (int)i;                                /* 蓝牙立体声最优，直接选定 */
            break;
        }
    }
    return best >= 0 ? best : fallback;
}

/* 用选定设备打开 waveOut；失败回退 WAVE_MAPPER */
static MMRESULT open_best_output(HWAVEOUT *hwo, const WAVEFORMATEX *fmt) {
    int dev = pick_best_output();
    MMRESULT mr = (dev >= 0)
        ? waveOutOpen(hwo, (UINT)dev, fmt, (DWORD_PTR)waveOutProc, 0, CALLBACK_FUNCTION)
        : MMSYSERR_NOERROR;   /* 无候选，走下方 WAVE_MAPPER 兜底 */
    if (dev >= 0 && mr == MMSYSERR_NOERROR) return mr;
    return waveOutOpen(hwo, WAVE_MAPPER, fmt, (DWORD_PTR)waveOutProc, 0, CALLBACK_FUNCTION);
}

static void reopen_output(void) {
    if (!g_ctx.data || g_ctx.dataSize == 0) return;
    if (g_ctx.state != STATE_PLAYING) return;   /* 已停止/暂停则放弃重开，避免与 stop 竞争 */
    g_ctx.closing = TRUE;
    if (g_ctx.hwo) {
        waveOutReset(g_ctx.hwo);
        waveOutClose(g_ctx.hwo);
        g_ctx.hwo = NULL;
    }
    g_ctx.closing = FALSE;
    MMRESULT mr = open_best_output(&g_ctx.hwo, &g_ctx.fmt);
    if (mr != MMSYSERR_NOERROR) {
        g_ctx.hwo = NULL;
        g_ctx.watchFailCnt++;
        return;
    }
    g_ctx.watchFailCnt = 0;
    if (g_ctx.volume > 0) {
        WORD v = (WORD)(g_ctx.volume * 0xFFFF / 100);
        waveOutSetVolume(g_ctx.hwo, MAKELONG(v, v));
    }
    /* 从当前播放位置重灌缓冲（进度不丢） */
    DWORD pos = g_ctx.pos;
    g_ctx.pendingBuffers = 0;
    for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
    for (int i = 0; i < MAX_BUFFERS && pos < g_ctx.dataSize; i++) {
        InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 1);
        g_ctx.pos = pos;
        if (fill_buffer(g_ctx.hwo, &g_ctx.hdr[i], i) != 0) {
            InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 0);
            break;
        }
        pos = g_ctx.pos;
    }
    g_ctx.pos = pos;
    g_ctx.watchLastPos = g_ctx.playedPos;   /* 重置看门狗基准 */
    g_ctx.watchStallTicks = 0;
}

static volatile LONG g_reopenPending = 0;   /* 防止重开风暴（同一时刻只允许一次后台重开） */

/* 看门狗检测到输出卡死时，在独立线程执行重开，
 * 避免 waveOutReset/Close/Open 阻塞 UI 线程（getPosition 由 Swing 定时器在 EDT 调用）。 */
static DWORD WINAPI reopen_thread_proc(LPVOID p) {
    (void)p;
    if (g_ctx.backend == 1) wasapi_reopen(); else reopen_output();
    InterlockedExchange(&g_reopenPending, 0);
    return 0;
}

static void watchdog_check(void) {
    if (g_ctx.backend == 1) {
        /* WASAPI 看门狗：同一停滞检测，恢复走 wasapi_reopen */
        if (g_ctx.state != STATE_PLAYING || !g_ctx.wcl || g_ctx.dataSize == 0 || g_ctx.wFinish) {
            g_ctx.watchStallTicks = 0;
            return;
        }
        DWORD p = (DWORD)g_ctx.playedPos;
        if (p == g_ctx.watchLastPos) {
            if (g_ctx.watchFailCnt >= 5) {
                if (++g_ctx.watchStallTicks > 600) g_ctx.watchStallTicks = 0;
                return;
            }
            if (++g_ctx.watchStallTicks > 60) {
                g_ctx.watchStallTicks = 0;
                if (InterlockedCompareExchange(&g_reopenPending, 1, 0) == 0) {
                    HANDLE h = CreateThread(NULL, 0, reopen_thread_proc, NULL, 0, NULL);
                    if (!h) InterlockedExchange(&g_reopenPending, 0);
                    else CloseHandle(h);
                }
            }
        } else {
            g_ctx.watchLastPos = p;
            g_ctx.watchStallTicks = 0;
        }
        return;
    }
    if (g_ctx.state != STATE_PLAYING || !g_ctx.hwo || g_ctx.dataSize == 0) {
        g_ctx.watchStallTicks = 0;
        return;
    }
    if (g_ctx.pendingBuffers == 0) {   /* 缓冲已播完（自然结束流程） */
        g_ctx.watchStallTicks = 0;
        return;
    }
    DWORD p = (DWORD)g_ctx.playedPos;
    if (p == g_ctx.watchLastPos) {
        /* 位置没动。约 33ms/查询 × 60 ≈ 2 秒视为卡死；连续失败则退避（最多每 ~20s 试一次） */
        if (g_ctx.watchFailCnt >= 5) {
            if (++g_ctx.watchStallTicks > 600) g_ctx.watchStallTicks = 0;   /* 20s 退避 */
            return;
        }
        if (++g_ctx.watchStallTicks > 60) {
            g_ctx.watchStallTicks = 0;
            /* 后台线程重开输出，不阻塞 UI 线程 */
            if (InterlockedCompareExchange(&g_reopenPending, 1, 0) == 0) {
                HANDLE h = CreateThread(NULL, 0, reopen_thread_proc, NULL, 0, NULL);
                if (!h) InterlockedExchange(&g_reopenPending, 0);
                else CloseHandle(h);
            }
        }
    } else {
        g_ctx.watchLastPos = p;
        g_ctx.watchStallTicks = 0;
    }
}

JNIEXPORT jlong JNICALL Java_audio_player_AudioEngine_getPosition(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    watchdog_check();   /* 顺带检查输出是否卡死（播放中每 33ms 调用一次） */
    if (g_ctx.bytesPerSec == 0) return 0;
    return (jlong)((jlong)g_ctx.playedPos * 1000 / g_ctx.bytesPerSec);
}

JNIEXPORT jlong JNICALL Java_audio_player_AudioEngine_getDuration(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_ctx.bytesPerSec == 0 || g_ctx.dataSize == 0) return 0;
    return (jlong)((jlong)g_ctx.dataSize * 1000 / g_ctx.bytesPerSec);
}

/* 设置某段 EQ 增益（band 0-4，gain -12 ~ +12 dB） */
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setEQ(JNIEnv *env, jclass cls, jint band, jint gain) {
    (void)env; (void)cls;
    if (band < 0 || band >= EQ_BANDS) return;
    if (gain < -12) gain = -12;
    if (gain > 12) gain = 12;
    g_eqGain[band] = gain;
    eq_refresh();
    eq_reset_state();
}

/* 音效模式：0=关闭 2=环绕（mid/side 展宽） 4=人声增强（mid 突出） 5=混响 6=杜比环绕 7=去伴奏 8=黑胶 9=磁带 10=电子管 11=HRTF虚拟环绕 */
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setEffect(JNIEnv *env, jclass cls, jint mode) {
    (void)env; (void)cls;
    g_effect = mode;
}

/* 当前输出链路位深：24=24bit PCM，16=回退到 16bit，32=float 引擎（UI 显示用） */
JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_getOutputBits(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_ctx.wFloat) return 32;
    return g_ctx.wBitsOut ? g_ctx.wBitsOut : 16;
}

JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setRealtimeMaster(JNIEnv *env, jclass cls, jint level) {
    (void)env; (void)cls;
    /* 实时母带总线：0=关 1=轻 2=中 3=强 4=中国风；切档清分频/包络状态，防爆音 */
    if (level < 0) level = 0;
    if (level > 4) level = 4;
    g_masterOn = level;
    g_mFs = 0.0;
}

JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setSuperRes(JNIEnv *env, jclass cls, jint on) {
    (void)env; (void)cls;
    /* 臻境超解析（DSP 加工型音质档）：on=1 开启高频重建 + 瞬态恢复；切档清状态防首拍过响。 */
    g_superRes = on ? 1 : 0;
    for (int c = 0; c < 2; c++) {
        g_srX1[c] = g_srY1[c] = g_srX2[c] = g_srY2[c] = g_srX3[c] = g_srY3[c] = 0.0;
        g_srEnvFast[c] = g_srEnvSlow[c] = 0.0;
    }
    g_srFs = 0.0;   /* 强制下一块重算系数 */
}

/* 4.1.4 专业混响台：on 开关，mode 0房间1大厅2板式3弹簧4教堂，wet 0~1，preMs 预延迟毫秒，
 * decaySec 衰减秒，damp 0~1 高频阻尼。参数变化即重建延迟线，清状态防爆音。 */
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setReverb(JNIEnv *env, jclass cls,
        jint on, jint mode, jdouble wet, jdouble preMs, jdouble decaySec, jdouble damp) {
    (void)env; (void)cls;
    g_revOn = on ? 1 : 0;
    g_revMode = mode;
    if (wet < 0) wet = 0;
    if (wet > 1) wet = 1;
    if (preMs < 0) preMs = 0;
    if (preMs > 200) preMs = 200;
    if (decaySec < 0.2) decaySec = 0.2;
    if (decaySec > 8.0) decaySec = 8.0;
    if (damp < 0) damp = 0;
    if (damp > 1) damp = 1;
    g_revWet = wet; g_revPreMs = preMs; g_revDecay = decaySec; g_revDamp = damp;
    if (g_revOn) {
        double fs = g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0;
        rev2_setup(fs);
    }
}

/* 声道平衡：-100 全左 ~ 0 居中 ~ +100 全右 */
JNIEXPORT void JNICALL Java_audio_player_AudioEngine_setBalance(JNIEnv *env, jclass cls, jint bal) {
    (void)env; (void)cls;
    if (bal < -100) bal = -100;
    if (bal > 100) bal = 100;
    InterlockedExchange((volatile LONG *)&g_balance, bal);
}

/* 跳转到指定毫秒位置（播放中/暂停中均可） */
JNIEXPORT jint JNICALL Java_audio_player_AudioEngine_seek(JNIEnv *env, jclass cls, jlong ms) {
    (void)env; (void)cls;
    if ((!g_ctx.hwo && !g_ctx.wcl) || g_ctx.dataSize == 0 || g_ctx.bytesPerSec == 0) return -1;
    DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
    DWORD target = (DWORD)((jlong)ms * g_ctx.bytesPerSec / 1000);
    target -= target % block;
    if (target >= g_ctx.dataSize) {
        target = g_ctx.dataSize - (g_ctx.dataSize % block);
    }
    eq_reset_state();   /* 跳转后清滤波状态，避免爆音 */
    reverb_init(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0);  /* 跳转后清混响 */
    if (g_revOn) rev2_setup(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0);  /* 新混响通路同步重置 */

    if (g_ctx.backend == 1) {
        /* WASAPI：整链重建（Stop→释放→重建→从目标位置续播） */
        int wasPlaying = (g_ctx.state == STATE_PLAYING);
        wasapi_stop();
        g_ctx.wSrcPos = (double)target / block;
        g_ctx.pos = target;
        g_ctx.playedPos = target;
        if (wasapi_start() != 0) {
            /* 重建失败：回退 waveOut 续播 */
            g_ctx.hwo = NULL;
            MMRESULT mr = open_best_output(&g_ctx.hwo, &g_ctx.fmt);
            if (mr != MMSYSERR_NOERROR) return -1;
            if (g_ctx.volume > 0) {
                WORD v = (WORD)(g_ctx.volume * 0xFFFF / 100);
                waveOutSetVolume(g_ctx.hwo, MAKELONG(v, v));
            }
            g_ctx.pendingBuffers = 0;
            for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
            g_ctx.pos = target;
            for (int i = 0; i < MAX_BUFFERS && g_ctx.pos < g_ctx.dataSize; i++) {
                InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 1);
                if (fill_buffer(g_ctx.hwo, &g_ctx.hdr[i], i) != 0) {
                    InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 0);
                    break;
                }
            }
            if (wasPlaying) InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PLAYING);
            else waveOutPause(g_ctx.hwo);
            return 0;
        }
        if (!wasPlaying) {
            g_ctx.wcl->lpVtbl->Stop(g_ctx.wcl);
            InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_PAUSED);
        }
        return 0;
    }
    /* 打断当前缓冲流 */
    g_ctx.closing = TRUE;
    waveOutReset(g_ctx.hwo);
    g_ctx.closing = FALSE;
    g_ctx.pendingBuffers = 0;
    for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
    g_ctx.pos = target;
    g_ctx.playedPos = target;
    eq_reset_state();   /* 跳转后清滤波状态，避免爆音 */
    reverb_init(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0);  /* 跳转后清混响 */
    if (g_revOn) rev2_setup(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100.0);  /* 新混响通路同步重置 */

    /* 重新提交缓冲（环形池） */
    for (int i = 0; i < MAX_BUFFERS && g_ctx.pos < g_ctx.dataSize; i++) {
        InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 1);
        if (fill_buffer(g_ctx.hwo, &g_ctx.hdr[i], i) != 0) {
            InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 0);
            break;
        }
    }
    /* 恢复之前的播放/暂停状态 */
    int prev = (int)g_ctx.state;
    if (prev == STATE_PAUSED) waveOutPause(g_ctx.hwo);
    return 0;
}

/* =====================================================================
 * WASAPI 播放后端（Windows Audio Session API）
 * ---------------------------------------------------------------------
 * 优先级高于 waveOut：play() 先尝试 WASAPI，初始化失败自动回退 waveOut。
 * 要点：
 *  - 共享模式 + 事件回调（event-driven），缓冲由专用音频线程填充；
 *  - 引擎格式必须用 GetMixFormat()（本机为 48kHz/32bit float）——
 *    直接传 44.1k/16bit PCM 在这类引擎上会返回 AUDCLNT_E_DEVICE_INVALIDATED；
 *  - 源数据（16bit PCM，任意采样率）在填充线程内做
 *    线性插值重采样 + int16→float 转换 + 音量数字增益；
 *  - EQ/音效/平衡/混响复用现有 eq_process()（int16 域）。
 * ===================================================================== */

/* WAVEFORMATEXTENSIBLE SubFormat 判断用的两个 GUID */
static const GUID kSubFmtFloat = {0x00000003, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};
static const GUID kSubFmtPcm   = {0x00000001, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};

/* 释放 WASAPI 资源（不等待线程，仅释放 COM/缓冲；线程退出由调用方保证） */
static void wasapi_release_locked(void) {
    if (g_ctx.wcl) {
        g_ctx.wcl->lpVtbl->Stop(g_ctx.wcl);
        g_ctx.wcl->lpVtbl->Release(g_ctx.wcl);
        g_ctx.wcl = NULL;
    }
    if (g_ctx.wrc) { g_ctx.wrc->lpVtbl->Release(g_ctx.wrc); g_ctx.wrc = NULL; }
    if (g_ctx.wevt) { CloseHandle(g_ctx.wevt); g_ctx.wevt = NULL; }
    if (g_ctx.wfBuf) { free(g_ctx.wfBuf); g_ctx.wfBuf = NULL; }
    if (g_ctx.wtmp) { free(g_ctx.wtmp); g_ctx.wtmp = NULL; }
}

/* ---------- WSOLA 实时变调（v2：时长不变、音质干净） ---------- */
#define WSOLA_N       1024
#define WSOLA_H       256
#define WSOLA_SEARCH  96

/* 在锁内填充 avail 个输出帧：源数据(EQ后) → WSOLA重采样 → float/int16 → 引擎缓冲。 */
static void wasapi_fill_locked(UINT32 avail) {
    DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
    WORD  srcCh  = g_ctx.fmt.nChannels ? g_ctx.fmt.nChannels : 2;
    /* pitch 平滑：当前比例向目标指数趋近，避免切换突变爆音 */
    if (g_ctx.wPitchCur <= 0.01) g_ctx.wPitchCur = g_ctx.wPitchRatio;
    g_ctx.wPitchCur += (g_ctx.wPitchRatio - g_ctx.wPitchCur) * 0.08;
    if (g_ctx.wPitchCur < 0.5) g_ctx.wPitchCur = 0.5;
    if (g_ctx.wPitchCur > 2.0) g_ctx.wPitchCur = 2.0;
    double effRatio = g_ctx.wRatio * g_ctx.wPitchCur;   /* 实际重采样比例（含平滑变调） */
    double lpfAlpha = (g_ctx.wPitchCur > 1.0) ? (1.0 / g_ctx.wPitchCur) : 1.0;  /* 升key时压镜像 */
    BYTE *src    = g_ctx.data + (DWORD)(g_ctx.wSrcPos * block);
    DWORD srcAvailFrames = (g_ctx.dataSize - (DWORD)(g_ctx.wSrcPos * block)) / block;

    /* 当前块的起始字节（供 eq_process 淡入定位） */
    g_ctx.pos = (DWORD)(g_ctx.wSrcPos * block);

    DWORD outCap = (srcAvailFrames > 0) ? (DWORD)((double)srcAvailFrames / effRatio) : 0;
    UINT32 frames = (avail < outCap) ? avail : outCap;

    if (frames > 0) {
        /* 1) 读源帧并规整为双声道到 wtmp（EQ 在双声道域工作） */
        DWORD srcFrames = (DWORD)(frames * effRatio) + 1;
        if (srcFrames > srcAvailFrames) srcFrames = srcAvailFrames;
        if (srcCh == 2) {
            memcpy(g_ctx.wtmp, src, (size_t)srcFrames * 4);
        } else {
            for (DWORD i = 0; i < srcFrames; i++) {
                short L, R;
                if (srcCh == 1) {
                    L = R = *(short *)(src + (size_t)i * block);
                } else {
                    L = *(short *)(src + (size_t)i * block);
                    R = *(short *)(src + (size_t)i * block + 2);
                }
                g_ctx.wtmp[i * 2] = L;
                g_ctx.wtmp[i * 2 + 1] = R;
            }
        }
        /* 诊断：源数据是否静音（判断转码/源文件问题） */
        static int diagSrcZero = 0, diagCnt = 0;
        static long diagTooLarge = 0;
        int srcNz = 0;
        for (DWORD i = 0; i < srcFrames * 2; i++) if (g_ctx.wtmp[i] != 0) { srcNz = 1; break; }
        if (!srcNz) diagSrcZero++;
        /* 2) EQ/音效/平衡（bit-perfect 直通时跳过，源码直出） */
        if (!g_bitPerfect) {
            eq_process(g_ctx.wtmp, srcFrames);
        }

        /* 3) WSOLA 重采样 → wfBuf；应用音量数字增益 */
        double vol = (double)g_ctx.wVol / 100.0;
        if (g_ctx.wFloat) {
            float *out = g_ctx.wfBuf;
            /* 把 EQ 后的 int16 转 float 临时缓冲 */
            static float tmpL[8192], tmpR[8192];
            int nFrames = (int)srcFrames;
            if (nFrames > 8192) nFrames = 8192;
            for (int i = 0; i < nFrames; i++) {
                tmpL[i] = g_ctx.wtmp[i * 2] / 32768.0f;
                tmpR[i] = g_ctx.wtmp[i * 2 + 1] / 32768.0f;
            }
            /* WSOLA 流式处理：从 wsolaSrcPos 开始，每 H 样本输出一帧，带波形相似搜索 */
            int outDone = 0;
            double srcPos = g_ctx.wsolaSrcPos;
            double srcStep = WSOLA_H / g_ctx.wPitchCur;   /* 源端每输出一帧推进量 */
            static float ovL[WSOLA_N], ovR[WSOLA_N];
            static int prevBase = -1;   /* 上一帧在源端的起始位置 */
            if (!g_ctx.wsolaInit) {
                for (int i = 0; i < WSOLA_N; i++) { ovL[i] = 0; ovR[i] = 0; }
                prevBase = -1;
                g_ctx.wsolaInit = 1;
            }
            #define OVERLAP_LEN (WSOLA_N - WSOLA_H)   /* 768 */
            while (outDone < (int)frames) {
                /* 理论位置 = 上一帧位置 + srcStep；首帧直接用 srcPos */
                int theoryBase = (prevBase < 0) ? (int)srcPos : (prevBase + (int)srcStep);
                /* 在 theoryBase ± SEARCH 内找与上一帧尾最相似的对齐点 */
                int bestBase = theoryBase;
                double bestCorr = -1e30;
                int searchLo = theoryBase - WSOLA_SEARCH;
                int searchHi = theoryBase + WSOLA_SEARCH;
                if (searchLo < 0) searchLo = 0;
                if (searchHi + WSOLA_N > nFrames) searchHi = nFrames - WSOLA_N;
                if (searchHi < searchLo) searchHi = searchLo;
                for (int cand = searchLo; cand <= searchHi; cand++) {
                    /* 互相关：cand 处新帧前段 vs 上一帧尾 ovL[0..OVERLAP_LEN-1] */
                    double c = 0.0;
                    for (int i = 0; i < OVERLAP_LEN; i += 4) {   /* 步长4加速 */
                        c += ovL[i] * tmpL[cand + i];
                        c += ovR[i] * tmpR[cand + i];
                    }
                    if (c > bestCorr) { bestCorr = c; bestBase = cand; }
                }
                int base = bestBase;
                if (base + WSOLA_N > nFrames) break;
                /* Hann 窗重叠相加 */
                for (int i = 0; i < WSOLA_H && outDone < (int)frames; i++) {
                    double curW = 0.5 - 0.5 * cos(2.0 * 3.14159265 * (i + OVERLAP_LEN/2.0) / (WSOLA_N - 1));
                    double prevW = 1.0 - curW;
                    float curL = tmpL[base + i + OVERLAP_LEN/2];
                    float curR = tmpR[base + i + OVERLAP_LEN/2];
                    float ov = ovL[i + OVERLAP_LEN/2];
                    float ovRv = ovR[i + OVERLAP_LEN/2];
                    float l = (float)(curL * curW + ov * prevW) * (float)vol;
                    float r = (float)(curR * curW + ovRv * prevW) * (float)vol;
                    if (g_ctx.wChOut == 1) out[outDone] = l;
                    else { out[outDone*2] = l; out[outDone*2+1] = r; }
                    outDone++;
                }
                /* 保存本帧后段作为下一帧重叠（前 OVERLAP_LEN 样本） */
                for (int i = 0; i < OVERLAP_LEN; i++) {
                    if (base + WSOLA_H + i < nFrames) {
                        ovL[i] = tmpL[base + WSOLA_H + i];
                        ovR[i] = tmpR[base + WSOLA_H + i];
                    }
                }
                prevBase = base;
                srcPos = base + srcStep;
            }
            g_ctx.wsolaSrcPos = srcPos;
            /* 剩余填静音 */
            for (; outDone < (int)frames; outDone++) {
                if (g_ctx.wChOut == 1) out[outDone] = 0;
                else { out[outDone*2] = 0; out[outDone*2+1] = 0; }
            }
            /* 诊断：输出是否静音 */
            int outNz = 0;
            for (UINT32 i = 0; i < frames * g_ctx.wChOut; i++) if (out[i] != 0.0f) { outNz = 1; break; }
            if (++diagCnt % 100 == 0) {
                float s0 = (frames > 0) ? out[0] : 0.0f;
                float s1 = (frames > 0) ? out[1] : 0.0f;
                float sl = (frames > 0) ? out[(frames - 1) * g_ctx.wChOut] : 0.0f;
                diag_log("WASAPI fill: frames=%u srcAvail=%u ratio=%.4f wVol=%d src静音批次=%d 输出非零=%d 样本[0]=%.1f [1]=%.1f [末]=%.1f TOO_LARGE=%ld",
                         frames, srcAvailFrames, g_ctx.wRatio, (int)g_ctx.wVol, diagSrcZero, outNz, s0, s1, sl, diagTooLarge);
                diagSrcZero = 0;
                diagTooLarge = 0;
            }
        } else {
            /* 引擎为 PCM 输出：插值 → 16bit，或 24bit（臻境 24bit 链路，带 TPDF 抖动） */
            int use24 = (g_ctx.wBitsOut == 24 && !g_ctx.wFloat);
            short *out = (short *)g_ctx.wfBuf;
            unsigned char *out24 = (unsigned char *)g_ctx.wfBuf;
            for (UINT32 i = 0; i < frames; i++) {
                double sp = (double)i * effRatio;
                int si = (int)sp;
                double frac = sp - si;
                if (srcFrames < 2) si = 0;
                else if (si >= (int)srcFrames - 1) si = (int)srcFrames - 2;
                double l = (g_ctx.wtmp[si * 2]     * (1.0 - frac)
                          + g_ctx.wtmp[(si + 1) * 2] * frac) * vol;
                double r = (g_ctx.wtmp[si * 2 + 1] * (1.0 - frac)
                          + g_ctx.wtmp[(si + 1) * 2 + 1] * frac) * vol;
                g_ctx.wLpfL = g_ctx.wLpfL + lpfAlpha * (l - g_ctx.wLpfL);
                g_ctx.wLpfR = g_ctx.wLpfR + lpfAlpha * (r - g_ctx.wLpfR);
                l = g_ctx.wLpfL; r = g_ctx.wLpfR;
                if (l < -32768.0) l = -32768.0; else if (l > 32767.0) l = 32767.0;
                if (r < -32768.0) r = -32768.0; else if (r > 32767.0) r = 32767.0;
                if (use24) {
                    if (g_ctx.wChOut == 1) {
                        store_pcm24(out24 + (size_t)i * 3, l, tpdf_dither());
                    } else {
                        store_pcm24(out24 + (size_t)i * 6,     l, tpdf_dither());
                        store_pcm24(out24 + (size_t)i * 6 + 3, r, tpdf_dither());
                    }
                } else if (g_ctx.wChOut == 1) {
                    out[i] = (short)l;
                } else {
                    out[i * 2] = (short)l;
                    out[i * 2 + 1] = (short)r;
                }
            }
        }

        /* GetBuffer 可能因引擎可写不足返回 BUFFER_TOO_LARGE：递减重试，避免整轮跳过欠载 */
        UINT32 toFill = frames;
        while (toFill > 0) {
            BYTE *dst = NULL;
            HRESULT hr = g_ctx.wrc->lpVtbl->GetBuffer(g_ctx.wrc, toFill, &dst);
            if (FAILED(hr) || !dst) {
                if (hr != AUDCLNT_E_BUFFER_TOO_LARGE) {
                    diag_log("GetBuffer FAIL hr=0x%08lx frames=%u", (unsigned long)hr, toFill);
                } else {
                    InterlockedIncrement(&diagTooLarge);
                }
                toFill /= 2;   /* 可写不足：减半重试 */
                continue;
            }
            size_t bytes = (size_t)toFill * g_ctx.wChOut * (g_ctx.wFloat ? 4 : (g_ctx.wBitsOut == 24 ? 3 : 2));
            memcpy(dst, g_ctx.wfBuf, bytes);
            g_ctx.wrc->lpVtbl->ReleaseBuffer(g_ctx.wrc, toFill, 0);
            /* 4) 推进源游标（double 精确累计，防长时间播放漂移） */
            g_ctx.wSrcPos += (double)toFill * effRatio;
            g_ctx.pos = (DWORD)(g_ctx.wSrcPos * block);
            break;
        }
        if (toFill == 0) diag_log("GetBuffer 持续失败 frames=%u", frames);
    }

    if (frames < avail) {
        /* 源数据已尽：剩余帧填静音，游标推到源末尾，等待引擎播空 */
        diag_log("WASAPI fill源尽: wFinish=1 pos=%u dataSize=%u avail=%u frames=%u ratio=%.4f",
                 g_ctx.pos, g_ctx.dataSize, avail, frames, g_ctx.wRatio);
        UINT32 silent = avail - frames;
        BYTE *dst = NULL;
        if (SUCCEEDED(g_ctx.wrc->lpVtbl->GetBuffer(g_ctx.wrc, silent, &dst)) && dst) {
            memset(dst, 0, (size_t)silent * g_ctx.wChOut * (g_ctx.wFloat ? 4 : (g_ctx.wBitsOut == 24 ? 3 : 2)));
            g_ctx.wrc->lpVtbl->ReleaseBuffer(g_ctx.wrc, silent, 0);
        }
        g_ctx.wSrcPos = (double)g_ctx.dataSize / block;   /* 提交位置精确到末尾 */
        g_ctx.pos = g_ctx.dataSize;
        InterlockedExchange((volatile LONG *)&g_ctx.wFinish, 1);   /* 数据已尽 */
    }
}

/* WASAPI 音频填充线程：事件驱动，每块填充一次 */
static DWORD WINAPI wasapi_thread_proc(LPVOID p) {
    (void)p;
    DWORD taskIdx = 0;
    AvSetMmThreadCharacteristicsW(L"Pro Audio", &taskIdx);
    int evtHits = 0, timeoutHits = 0, loopCnt = 0;
    while (InterlockedCompareExchange((volatile LONG *)&g_ctx.wthreadRun, 1, 1) == 1) {
        DWORD wr = WaitForSingleObject(g_ctx.wevt, 500);   /* 事件驱动；超时兜底 */
        if (wr == WAIT_OBJECT_0) evtHits++; else timeoutHits++;
        EnterCriticalSection(&g_ctx.wlock);
        UINT32 pad = 0;
        HRESULT hrPad = g_ctx.wcl ? g_ctx.wcl->lpVtbl->GetCurrentPadding(g_ctx.wcl, &pad) : E_FAIL;
        if (FAILED(hrPad)) {
            diag_log("GetCurrentPadding FAIL hr=0x%08lx (pad保持0)", (unsigned long)hrPad);
            pad = 0;
        }
        UINT32 avail = g_ctx.wbufFrames - pad;
        DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
        if (avail > 0 && !g_ctx.wFinish) {   /* 数据尽后不再填充，等引擎播空 */
            UINT32 before = pad;
            wasapi_fill_locked(avail);
            /* 实际播放位置 = 已提交位置 - 引擎缓冲中尚未播放的部分 */
            DWORD padBytes = (DWORD)((double)before * g_ctx.wRatio * block);
            InterlockedExchange((volatile LONG *)&g_ctx.playedPos,
                                (LONG)(g_ctx.pos - padBytes));
            if (g_ctx.playedPos < 0) InterlockedExchange((volatile LONG *)&g_ctx.playedPos, 0);
            if (g_ctx.playedPos > (LONG)g_ctx.dataSize) {
                InterlockedExchange((volatile LONG *)&g_ctx.playedPos, (LONG)g_ctx.dataSize);
            }
        }
        LeaveCriticalSection(&g_ctx.wlock);
        if (++loopCnt >= 100) {
            diag_log("WASAPI线程: evt=%d timeout=%d (超时占比%u%%)",
                     evtHits, timeoutHits, (unsigned)(timeoutHits * 100 / (evtHits + timeoutHits)));
            evtHits = 0; timeoutHits = 0; loopCnt = 0;
        }
        /* 数据已尽且引擎播空 → 自然结束（事件触发与超时兜底都检查） */
        if (g_ctx.wFinish) {
            UINT32 pad2 = 0;
            HRESULT hr2 = g_ctx.wcl ? g_ctx.wcl->lpVtbl->GetCurrentPadding(g_ctx.wcl, &pad2) : E_FAIL;
            if (FAILED(hr2)) {
                diag_log("结束判定 GetCurrentPadding FAIL hr=0x%08lx", (unsigned long)hr2);
                pad2 = 0;
            }
            if (pad2 == 0) {
                /* 缓冲已空：提交位置即最终已播位置 */
                DWORD final = g_ctx.pos > g_ctx.dataSize ? g_ctx.dataSize : g_ctx.pos;
                InterlockedExchange((volatile LONG *)&g_ctx.playedPos, (LONG)final);
                if (final >= g_ctx.dataSize) {
                    if (g_ctx.wcl) g_ctx.wcl->lpVtbl->Stop(g_ctx.wcl);
                    diag_log("WASAPI 自然结束 STOPPED pos=%u dataSize=%u", final, g_ctx.dataSize);
                    InterlockedExchange((volatile LONG *)&g_ctx.state, STATE_STOPPED);
                    InterlockedExchange((volatile LONG *)&g_ctx.wthreadRun, 0);
                }
            }
        }
    }
    return 0;
}

/* 尝试以 WASAPI 启动播放。成功返回 0，失败返回 -1（调用方回退 waveOut）。
 * 注意：不重置 g_ctx.wSrcPos —— play() 首播时自行置 0，重开输出时从断点续播。 */
static int wasapi_start(void) {
    static volatile LONG comInit = 0;
    if (InterlockedCompareExchange(&comInit, 1, 0) == 0) {
        if (FAILED(CoInitializeEx(NULL, COINIT_MULTITHREADED))) {
            InterlockedExchange(&comInit, 0);
            return -1;
        }
    }

    IMMDeviceEnumerator *en = NULL;
    IMMDevice *dev = NULL;
    HRESULT hr = CoCreateInstance(&CLSID_MMDeviceEnumerator, NULL, CLSCTX_ALL,
                                  &IID_IMMDeviceEnumerator, (void **)&en);
    if (FAILED(hr)) goto fail;
    hr = en->lpVtbl->GetDefaultAudioEndpoint(en, eRender, eConsole, &dev);
    en->lpVtbl->Release(en);
    if (FAILED(hr)) goto fail;

    IAudioClient *cl = NULL;
    hr = dev->lpVtbl->Activate(dev, &IID_IAudioClient, CLSCTX_ALL, NULL, (void **)&cl);
    dev->lpVtbl->Release(dev);
    if (FAILED(hr)) goto fail;

    /* 优先请求 24bit PCM（臻境 24bit 输出链路）：AUTOCONVERTPCM 负责转到引擎原生格式；
       个别驱动不支持 24bit 时自动回退 16bit，保证一定有声。 */
    WAVEFORMATEX pcm;
    memset(&pcm, 0, sizeof(pcm));
    pcm.wFormatTag = WAVE_FORMAT_PCM;
    pcm.nChannels = 2;
    pcm.nSamplesPerSec = 44100;
    pcm.wBitsPerSample = 24;
    pcm.nBlockAlign = 6;
    pcm.nAvgBytesPerSec = 44100 * 6;
    int outBits = 24;
    hr = cl->lpVtbl->Initialize(cl, AUDCLNT_SHAREMODE_SHARED,
                                AUDCLNT_STREAMFLAGS_EVENTCALLBACK
                                    | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM
                                    | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
                                0, 0, &pcm, NULL);
    if (FAILED(hr)) {
        pcm.wBitsPerSample = 16;
        pcm.nBlockAlign = 4;
        pcm.nAvgBytesPerSec = 44100 * 4;
        outBits = 16;
        hr = cl->lpVtbl->Initialize(cl, AUDCLNT_SHAREMODE_SHARED,
                                    AUDCLNT_STREAMFLAGS_EVENTCALLBACK
                                        | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM
                                        | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
                                    0, 0, &pcm, NULL);
    }
    if (FAILED(hr)) { cl->lpVtbl->Release(cl); goto fail; }
    int isFloat = 0;
    WORD  chOut = 2;
    DWORD fsOut = 44100;
    WORD  bits  = 16;

    UINT32 bufFrames = 0;
    hr = cl->lpVtbl->GetBufferSize(cl, &bufFrames);
    if (FAILED(hr) || bufFrames == 0) { cl->lpVtbl->Release(cl); goto fail; }

    HANDLE evt = CreateEvent(NULL, FALSE, FALSE, NULL);
    if (!evt) { cl->lpVtbl->Release(cl); goto fail; }
    hr = cl->lpVtbl->SetEventHandle(cl, evt);
    if (FAILED(hr)) { CloseHandle(evt); cl->lpVtbl->Release(cl); goto fail; }

    IAudioRenderClient *rc = NULL;
    hr = cl->lpVtbl->GetService(cl, &IID_IAudioRenderClient, (void **)&rc);
    if (FAILED(hr)) { CloseHandle(evt); cl->lpVtbl->Release(cl); goto fail; }

    /* 分配转换缓冲：wtmp 双声道(按最大重采样比例 10:1 预留，防高采样率源越界)，
       wfBuf 按引擎通道数 */
    short *wtmp = (short *)malloc(((size_t)bufFrames * 10 + 16) * 2 * sizeof(short));
    float *wbuf = (float *)malloc((size_t)bufFrames * chOut * sizeof(float));
    if (!wtmp || !wbuf) {
        if (wtmp) free(wtmp);
        if (wbuf) free(wbuf);
        rc->lpVtbl->Release(rc);
        CloseHandle(evt);
        cl->lpVtbl->Release(cl);
        goto fail;
    }

    /* 挂到全局（若曾初始化过锁则复用；首次 play 时初始化） */
    static volatile LONG lockInit = 0;
    if (InterlockedCompareExchange(&lockInit, 1, 0) == 0)
        InitializeCriticalSection(&g_ctx.wlock);

    EnterCriticalSection(&g_ctx.wlock);
    if (g_ctx.wcl) wasapi_release_locked();   /* 防重复启动残留 */
    if (g_ctx.wthread) {                      /* 上一音频线程已结束（自然播完），回收句柄 */
        WaitForSingleObject(g_ctx.wthread, 2000);
        CloseHandle(g_ctx.wthread);
        g_ctx.wthread = NULL;
    }
    g_ctx.wcl = cl;
    g_ctx.wrc = rc;
    g_ctx.wevt = evt;
    g_ctx.wfBuf = wbuf;
    g_ctx.wtmp = wtmp;
    g_ctx.wbufFrames = bufFrames;
    g_ctx.wFsOut = fsOut;
    g_ctx.wChOut = chOut;
    g_ctx.wFloat = isFloat;
    g_ctx.wBitsOut = outBits;   /* 24 或 16（填充时按此写样本） */
    g_ctx.wRatio = (double)(g_ctx.fmt.nSamplesPerSec ? g_ctx.fmt.nSamplesPerSec : 44100)
                   / (double)fsOut;
    if (g_ctx.wRatio <= 0.1 || g_ctx.wRatio > 10.0) {   /* 离谱比例（异常文件），回退 */
        wasapi_release_locked();
        LeaveCriticalSection(&g_ctx.wlock);
        goto fail;
    }
    if (g_ctx.wPitchRatio <= 0.01 || g_ctx.wPitchRatio > 100.0) g_ctx.wPitchRatio = 1.0;  /* 变调目标默认不变 */
    if (g_ctx.wPitchCur <= 0.01 || g_ctx.wPitchCur > 100.0) g_ctx.wPitchCur = g_ctx.wPitchRatio;  /* 平滑比例对齐目标 */
    g_ctx.wLpfL = 0.0; g_ctx.wLpfR = 0.0;
    g_ctx.wFinish = 0;
    InterlockedExchange((volatile LONG *)&g_ctx.wthreadRun, 1);
    /* 未设置过音量时默认 100%（与 waveOut 未 setVolume 时用系统音量一致） */
    InterlockedExchange((volatile LONG *)&g_ctx.wVol,
                        g_volEverSet ? g_ctx.volume : 100);

    /* 预填整个缓冲（锁内完成，线程尚未启动） */
    UINT32 pad = 0;
    cl->lpVtbl->GetCurrentPadding(cl, &pad);
    wasapi_fill_locked(bufFrames - pad);

    HANDLE th = CreateThread(NULL, 0, wasapi_thread_proc, NULL, 0, NULL);
    if (!th) {
        wasapi_release_locked();
        LeaveCriticalSection(&g_ctx.wlock);
        goto fail;
    }
    g_ctx.wthread = th;
    LeaveCriticalSection(&g_ctx.wlock);

    hr = cl->lpVtbl->Start(cl);
    if (FAILED(hr)) {
        /* 启动失败：停线程并回退 */
        InterlockedExchange((volatile LONG *)&g_ctx.wthreadRun, 0);
        SetEvent(g_ctx.wevt);
        WaitForSingleObject(g_ctx.wthread, 2000);
        CloseHandle(g_ctx.wthread);
        g_ctx.wthread = NULL;
        EnterCriticalSection(&g_ctx.wlock);
        wasapi_release_locked();
        LeaveCriticalSection(&g_ctx.wlock);
        goto fail;
    }
    g_ctx.backend = 1;
    return 0;

fail:
    g_ctx.backend = 0;
    return -1;
}

/* 停止并释放 WASAPI 后端（保持 data 数据，供后续复用） */
static void wasapi_stop(void) {
    if (!g_ctx.wcl && !g_ctx.wthread) return;
    InterlockedExchange((volatile LONG *)&g_ctx.wthreadRun, 0);
    if (g_ctx.wevt) SetEvent(g_ctx.wevt);
    if (g_ctx.wthread) {
        if (WaitForSingleObject(g_ctx.wthread, 1500) != WAIT_OBJECT_0) {
            /* 音频线程卡死（引擎异常挂起）：强杀 + 重建临界区，保 UI 不永久假死 */
            diag_log("WASAPI 音频线程卡死, TerminateThread 强杀 + 重建锁");
            TerminateThread(g_ctx.wthread, 0);
            WaitForSingleObject(g_ctx.wthread, 300);
            DeleteCriticalSection(&g_ctx.wlock);
            InitializeCriticalSection(&g_ctx.wlock);
        }
        CloseHandle(g_ctx.wthread);
        g_ctx.wthread = NULL;
    }
    EnterCriticalSection(&g_ctx.wlock);
    wasapi_release_locked();
    LeaveCriticalSection(&g_ctx.wlock);
    InterlockedExchange((volatile LONG *)&g_ctx.wFinish, 0);
    g_ctx.backend = 0;
}

/* WASAPI 输出重建（看门狗用）：保留播放位置，整链重启；失败回退 waveOut 续播 */
static void wasapi_reopen(void) {
    if (!g_ctx.data || g_ctx.dataSize == 0) return;
    if (g_ctx.state != STATE_PLAYING) return;
    double srcPos = g_ctx.wSrcPos;   /* 记住续播位置（wasapi_start 不重置） */
    diag_log("看门狗: WASAPI 停滞重建, playedPos=%ld srcPos=%.0f", g_ctx.playedPos, srcPos);
    wasapi_stop();
    if (wasapi_start() == 0) {
        diag_log("看门狗: WASAPI 重建成功, 续播 srcPos=%.0f", srcPos);
        g_ctx.watchFailCnt = 0;
        g_ctx.watchLastPos = g_ctx.playedPos;
        g_ctx.watchStallTicks = 0;
        return;
    }
    /* WASAPI 重建失败：回退 waveOut 从断点续播，绝不停声 */
    diag_log("看门狗: WASAPI 重建失败, 回退 waveOut 续播 srcPos=%.0f", srcPos);
    g_ctx.watchFailCnt++;
    DWORD block = g_ctx.fmt.nBlockAlign ? g_ctx.fmt.nBlockAlign : 4;
    if (g_ctx.hwo == NULL) {
        MMRESULT mr = open_best_output(&g_ctx.hwo, &g_ctx.fmt);
        if (mr != MMSYSERR_NOERROR) return;   /* waveOut 也打不开：保持现状，下轮再看门狗 */
        if (g_ctx.volume > 0) {
            WORD v = (WORD)(g_ctx.volume * 0xFFFF / 100);
            waveOutSetVolume(g_ctx.hwo, MAKELONG(v, v));
        }
    }
    DWORD pos = (DWORD)(srcPos * block);
    g_ctx.pendingBuffers = 0;
    for (int k = 0; k < MAX_BUFFERS; k++) InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[k], 0);
    g_ctx.pos = pos;
    for (int i = 0; i < MAX_BUFFERS && g_ctx.pos < g_ctx.dataSize; i++) {
        InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 1);
        if (fill_buffer(g_ctx.hwo, &g_ctx.hdr[i], i) != 0) {
            InterlockedExchange((volatile LONG *)&g_ctx.ringBusy[i], 0);
            break;
        }
    }
    g_ctx.watchLastPos = g_ctx.playedPos;
    g_ctx.watchStallTicks = 0;
}

