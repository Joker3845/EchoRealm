# 聆境 EchoRealm 4.x

一款 Windows 桌面音乐播放器：主程序用 **Java Swing** 编写，音频内核是用 **C** 写的 JNI 动态库（WASAPI / waveOut + DSP），配套一组 **Python** 工具脚本负责歌词 / 封面抓取、音频分析与 AI 辅助功能。

本仓库是 **4.x 分支** 的源码（同系列还有一条用 C++ 从零重写的 5.0 线，不在本仓库内）。

## 下载（Windows 绿色版）

不想自己编译的话，可以直接下载打好的免安装绿色包：[**Releases · v4.1.1**](https://github.com/Joker3845/EchoRealm/releases/latest)

两个包，按需选一个（都内置 ffmpeg + 便携 Python 3.14 运行时，解压到任意目录，双击 `EchoRealm-4.1\聆境4.0.exe` 即可启动——自带精简 Java 运行时，不用装 JDK）：

| 包 | 大小 | 内容 |
|---|---|---|
| `EchoRealm-4.1.1-win64.zip` | 约 117 MB | **标准版**：内置 ffmpeg + 便携 Python（numpy / mutagen / opencc / soundfile）——扫描、BPM / 调性 / 和弦、指纹、响度、变调、歌词抓取、转码、去乱码名全部开箱即用 |
| `EchoRealm-4.1.1-win64-ai.zip` | 约 430 MB | **AI 完整版**：标准版 + CPU 版 PyTorch / Demucs / librosa + htdemucs 模型权重（`torch_cache\`）——AI 人声 / 伴奏 / 分轨分离、AI Mood 情绪分析离线开箱即用，不用装任何 Python |

- 包内为 `聆境4.0.exe` + `runtime\` + `app\`（`MusicPlayer.jar`、依赖 jar、`audio_engine.dll`、Python 脚本、`bin\ffmpeg.exe`）+ `python3147\`（便携 Python 运行时；AI 完整版另有 `torch_cache\`），不含任何个人数据
- 内置的 ffmpeg 为 6.1.1 essentials build（GPL 许可，版权归 FFmpeg 项目），转码 / BPM 与和弦分析 / 母带 / 混音台等功能不用再另外配置
- 曲库 / 播放历史 / 收藏 / BPM 元数据用本地 **SQLite**（`music.db`），**不需要安装 MySQL**
- 用户数据统一放在 `%APPDATA%\EchoRealm`（配置、歌单、缓存、`music.db`，人声分离等输出在 `output\`）；老版本写在程序目录里的数据，首次启动会自动迁移过去
- **Python 查找顺序**：环境变量 `ECHOREALM_PYTHON` → 随包 `python3147\python.exe` → 系统 `python`。想用自己本机的 GPU 版 PyTorch 跑人声分离，把 `ECHOREALM_PYTHON` 指过去即可（随包版是 CPU 推理：一首 4 分钟歌约 20～30 分钟，GPU 约 1 分钟）
- 两项仍不随包分发（体积 / 版权原因），缺失时程序会给中文提示、不会无声失败：
  - **AI 换声（RVC）**：需要 `ai_covers.py` 与音色模型，把 `ai-vocal\` 目录放到安装根（或设环境变量 `ECHOREALM_AI_DIR`）即可启用
  - **AI 扒谱 / 旋律提取（Basic Pitch）**：需要 TensorFlow，随包 Python 3.14 装不了，自行装 Python 3.11 + `pip install basic-pitch`，程序会自动找装得上的那个 Python

## 界面截图

| 曲库 · 逐字歌词 | 曲库 · BPM / 调性分析 |
|---|---|
| ![主界面：曲库与逐字歌词](docs/screenshot-lyrics.png) | ![主界面：曲库与 BPM / 调性分析](docs/screenshot-library.png) |

![大播放页：全局壁纸 + 实时频谱 + 逐字歌词 + KTV 模式](docs/screenshot-player.png)

![混音台 3.0：六轨分轨波形 + 通道条 + EQ + 效果链 + 导出分轨](docs/screenshot-mixer.png)

![编曲台：多轨钢琴卷帘 + 和弦进行 + 音色库 + 导出 MIDI / WAV](docs/screenshot-composer.png)

## 功能模块

| 模块 | 入口文件 | 说明 |
|---|---|---|
| 主播放器 | `MusicPlayerApp.java` | 播放控制、播放列表与曲库视图、歌词显示、壁纸、迷你模式、桌面歌词、搜索、主题等 |
| 作曲 / 扒谱工作台 | `ComposerPanel.java`、`ComposerApp.java` | 作曲、和弦 / 旋律 / BPM 分析的界面 |
| 音频内核（JNI） | `AudioEngine.java` + `src/c/audio_engine.c` | WASAPI 事件驱动 + waveOut 回退；10 段均衡器（31.5Hz–16kHz，±12dB）；环绕 / 人声增强 / 混响 / 杜比 / 去伴奏；内嵌 dr_libs 直接解码 MP3 / FLAC |
| 音效与母带 | `MasteringEngine`、`EffectChainEngine`、`CompressorEngine`、`DelayEngine`、`NoiseReduceEngine`、`SideChainEngine`、`StereoEngine`、`AmbienceEngine`、`KtvEngine` | 母带处理、效果链、压缩、延迟、降噪、侧链、立体声展宽、环境音效、KTV 伴唱等 |
| 在线检索 | `OnlineMusic.java` | 在线歌曲搜索、歌词 / 封面多源抓取（调用第三方公开接口） |
| 曲库数据库 | `MusicPlayerDB.java` | 本地 SQLite（`%APPDATA%\EchoRealm\music.db`，免安装）：歌曲元数据、播放历史、收藏、BPM 元数据；异常自动降级，不影响播放 |
| 路径与配置 | `AppPaths.java` | 程序目录 / 用户数据目录（`%APPDATA%\EchoRealm`）/ 输出目录统一约定，老版本数据自动迁移；Python、ffmpeg 的查找都走这里 |
| 工具脚本 | `src/python/*.py` | 见下方「Python 工具脚本」 |

## 目录结构

```
EchoRealm-4.0/
├── build.bat                编译 Java 源码并打包为 dist\MusicPlayer_<版本>.jar
├── run.bat                  以 classes\ + lib\ 直接启动（开发运行用）
├── MANIFEST.MF              jar 清单模板（主类 audio.player.MusicPlayerApp）
├── icon.png                 应用图标
├── gen_icon_green.py        图标生成脚本（需要 Pillow）
├── lib/                     第三方 jar：gson-2.10.1、sqlite-jdbc-3.46.1.0、slf4j-api / slf4j-nop 2.0.13
├── src/
│   ├── java/audio/player/   Java 源码（41 个文件，AppPaths 统一管理目录）
│   ├── c/                   音频内核 C 源码 + 单头解码库（dr_flac / dr_mp3 / dr_wav / minimp3）
│   └── python/              Python 工具脚本（17 个）
├── include/win32/           编译 C 内核用到的 7 个 Windows 头文件
├── docs/                    界面截图（README 引用）
├── LICENSE                  MIT
└── README.md
```

## 环境要求

- Windows 10 / 11 x64（项目只在 Windows 上开发、测试过）
- JDK 8 及以上（开发时使用 Eclipse Temurin 8）
- C 编译器：MSVC（Visual Studio，x64 本机工具命令提示符）或 MinGW-w64，用于编译 `audio_engine.dll`
- Python 3.9+（可选，仅工具脚本使用）：绿色包已内置便携 Python 3.14（标准版：`numpy` / `mutagen` / `opencc` / `soundfile`；AI 完整版另含 `torch` CPU / `demucs` / `librosa` 与 htdemucs 权重），不用另装；自己有 Python 环境可用环境变量 `ECHOREALM_PYTHON` 指定。`basic-pitch`（扒谱 / 旋律）需要 TensorFlow，仅支持到 Python 3.11，程序会自动挑装得上的解释器
- ffmpeg.exe（可选）：绿色包已内置在 `app\bin\`；自己构建时可放 `app\bin\ffmpeg.exe`、设环境变量 `ECHOREALM_FFMPEG`，或让它在 PATH 里
- 曲库数据库：无需安装，内置 SQLite（数据文件 `%APPDATA%\EchoRealm\music.db`）

## 构建与运行

### 1. 编译并运行 Java 主程序

在仓库根目录：

```bat
build.bat
run.bat
```

- `build.bat` 会清空 `classes\`，用 `lib\` 下的 gson / sqlite-jdbc / slf4j 编译 `src\java\audio\player\*.java`，产物是 `dist\MusicPlayer_<版本>.jar`。脚本末尾的 `deploy` 分支（`build.bat deploy`）会把产物拷到 `..\4.0exe\聆境4.0\app`（打包目录位置不同的话改一下 `APPDIR` 即可）。
- `run.bat` 直接以 `classes\` + `lib\*` 启动主类 `audio.player.MusicPlayerApp`，也可以自己用 IDE 打开 `src\java` 作为源码根目录运行。用户数据统一写到 `%APPDATA%\EchoRealm`，不会弄脏仓库目录。

### 2. 编译 C 音频内核（audio_engine.dll）

命令来自 `src/c/audio_engine.c` 文件头注释（MSVC）：

```bat
cd src\c
cl /nologo /LD /O2 /Fe:audio_engine.dll audio_engine.c winmm.lib /I "%JAVA_HOME%\include" /I "%JAVA_HOME%\include\win32"
```

如果链接时提示 WASAPI 相关的 COM 符号未解析，再补上 `ole32.lib`。用 MinGW-w64（gcc）编译亦可，仓库里的 `include\win32` 就是编译所需的 Windows 头文件。

把生成的 `audio_engine.dll` 放到运行目录：`AudioEngine.java` 会依次在 `user.dir` 和 jar 所在目录查找并加载它；找不到时引擎不可用（`AudioEngine.AVAILABLE == false`），程序能启动但无法发声。

### 3. Python 工具脚本

脚本既被 Java 端按相对路径调用（`src\python\xxx.py`），也可以手动运行，参数说明见各文件头注释。

| 脚本 | 作用 |
|---|---|
| `scan_music.py` | 扫描音乐目录生成曲库清单 |
| `transcode.py` | 用 ffmpeg 把任意格式转成标准 WAV |
| `fetch_lyric.py` / `download_lyrics.py` | 网络歌词多源下载 |
| `fetch_cover.py` | 网络专辑封面多源抓取 |
| `translate_lyric.py` | 歌词翻译（百度翻译 API，需环境变量 `BAIDU_APP_ID` / `BAIDU_APP_KEY`） |
| `batch_t2s_lrc.py` | 批量歌词繁体转简体（opencc） |
| `fix_broken_names.py` | 清洗多歌手合唱下载残留的 `u0026` 之类乱名 |
| `bpm_detect.py` | BPM 检测 |
| `chord_detect.py` | 智能和弦识别 |
| `melody_detect.py` | 人声旋律提取为单音 MIDI |
| `transcribe.py` | AI 自动扒谱：旋律 WAV 转标准 MIDI |
| `mood_analyze.py` | AI Mood 智能歌单分析 |
| `loudness.py` | EBU R128 响度测量（LUFS） |
| `fingerprint.py` | 轻量音频指纹，匹配同一首歌的不同版本 |
| `time_stretch.py` | 变速不变调 / BPM 对齐 |
| `vocal_split.py` | AI 人声 / 伴奏分离（Demucs htdemucs，GPU / CPU 自动） |

绿色包内置 ffmpeg 与便携 Python 运行时（`python3147\`）；Demucs 模型权重只在「AI 完整版」里带（`torch_cache\`），AI 换声 RVC 的 `ai-vocal\` 引擎与音色模型不随包分发，按需放安装根或设 `ECHOREALM_AI_DIR`。

### 4. 本地曲库数据库（SQLite，免安装）

曲库、播放历史、收藏、BPM/调性元数据都存在用户数据目录下的 `music.db`（SQLite），由 `MusicPlayerDB.java` 首次启动自动建表，无需任何配置。也可以手动初始化 / 查看统计：

```bat
java -cp "classes;lib\*" audio.player.MusicPlayerDB init
```

数据库读写失败只影响播放历史 / 收藏入库，播放本身不受影响。

## 数据目录（用户数据）

程序目录（源码仓库或绿色包的 `app\`）只读；所有运行数据写到 **`%APPDATA%\EchoRealm`**（可用 `-Dechorealm.data=<dir>` 或环境变量 `ECHOREALM_DATA_DIR` 改到别处，做便携版）：

- 配置与缓存：`config.properties`、`playlist.json`、`recent.json`、`favorites.json`、`music_meta.json`、`fingerprints.json`、`loudness.json`、`hotkey_config.json`、`mini_player.json`、`mixpresets.json`、`mood.properties` 等
- 曲库与素材：`music.db`、`covers/`、`cache/`、`chords/`、`melodies/`、`transcribed/`、`composer_projects/`、`recordings/`
- 音频成品输出：`output\`（人声分离 / 混音台 / AI 换声，可用环境变量 `ECHOREALM_OUT_DIR` 覆盖）

老版本把数据写在程序目录里的，首次启动新版本时会自动复制过去（原文件保留不动）。

## 第三方组件与许可

| 组件 | 位置 | 许可 |
|---|---|---|
| Gson 2.10.1 | `lib/gson-2.10.1.jar` | Apache-2.0 |
| sqlite-jdbc 3.46.1.0（Xerial） | `lib/sqlite-jdbc-3.46.1.0.jar` | Apache-2.0 |
| SLF4J 2.0.13（api + nop） | `lib/slf4j-api-2.0.13.jar`、`lib/slf4j-nop-2.0.13.jar` | MIT |
| dr_flac / dr_mp3 / dr_wav | `src/c/dr_*.h` | 公有领域 或 MIT-0（David Reid，dr_libs） |
| minimp3 | `src/c/minimp3.h` | CC0（公有领域） |
| Windows 头文件（audioclient.h 等） | `include/win32/` | 版权归 Microsoft / MinGW-w64 项目所有 |
| ffmpeg、便携 Python 与依赖库 | 绿色包内置（`app\bin\ffmpeg.exe`、`python3147\`） | FFmpeg 为 GPL；Python 为 PSF License；numpy / scipy（BSD）、mutagen（GPL-2.0）、opencc（Apache-2.0）、PyTorch（BSD）、Demucs（MIT）等各归其许可 |
| Demucs htdemucs 模型权重 | 仅 AI 完整版 `torch_cache\` | 版权归 Demucs（Meta）作者，MIT |

本项目自身代码以 **MIT License** 发布，全文见 [LICENSE](LICENSE)。

## 已知限制

- 首次运行没有曲库：在界面里选择自己的音乐文件夹扫描（源码里已不再写死任何作者本机路径）。
- 标准版 / AI 完整版都自带 Python 运行时与 ffmpeg，核心脚本功能开箱即用；CPU 版 PyTorch 分离人声较慢（约 20～30 分钟 / 4 分钟歌），想快请用 `ECHOREALM_PYTHON` 指向自己的 GPU Python。
- AI 扒谱 / 旋律（Basic Pitch，需 TensorFlow + Python 3.11）与 AI 换声（`ai-vocal\` 引擎 + 音色模型）仍未随包分发，缺失时点击对应菜单会直接提示缺什么、放哪里，不影响其他功能与播放。
- 在线搜索、歌词、封面抓取使用的是第三方平台的公开接口，可能随时失效或变更；仅供学习交流，音乐内容与接口归各平台所有。
- 仅支持 Windows。