VERSION = "v2.10.0 WebUI"
VERSION_NUM = 21000

GITHUB_OWNER = "maomaoyexi"
GITHUB_REPO = "video-downloader"
EXE_NAME = "视频下载工具v2.10.0-GUI.exe"
UPDATE_HOSTS = {
    "github.com",
    "api.github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
}
MAX_UPDATE_SIZE = 512 * 1024 * 1024
IDLE_TIMEOUT = 30

LEGACY_ALL_SUBTITLE_LANGS = "all,-live_chat"
RECOMMENDED_SUBTITLE_LANGS = "ja.*,zh.*,zh-Hans,zh-Hant,en.*,ko.*"
DEFAULT_SUBTITLE_LANGS = "zh.*,zh-Hans,zh-Hant"

DEFAULT_CONFIG = {
    "PLATFORM": "YouTube",
    "RESOLUTION": "best",
    "CODEC": "best",
    "AUDIO_QUALITY": "best",
    "OUTPUT_FORMAT": "mp4",
    "MERGE_MODE": 1,  # 仅兼容旧配置；实际合并策略使用 AUDIO_MODE。
    "AUDIO_MODE": "0",
    "AUDIO_FORMAT": "mp3",
    "THREADS": 4,
    "SPEED_LIMIT": 0,
    "PROXY_ENABLED": 0,
    "PROXY_TYPE": "http",
    "PROXY_ADDR": "127.0.0.1",
    "PROXY_PORT": "7890",
    "USE_COOKIES": 1,
    "COOKIE_MODE": 1,
    "BROWSER_NAME": "chrome",
    "BROWSER_PROFILE": "Default",
    "HWACCEL": "cpu",
    "EMBED_META": 1,
    "DOWNLOAD_THUMB": 1,
    "DOWNLOAD_SUBTITLES": 0,
    "SUBTITLE_TYPE": "all",
    "SUBTITLE_LANGS": DEFAULT_SUBTITLE_LANGS,
    "WIN_FILENAMES": 1,
    "STRICT_FILENAME": 0,
    "NICO_COMMENTS": 0,
    "NICO_RECODE": 0,
    "TC_REMEMBER_PASSWORD": 0,
    "TC_SAVE_PASSWORD_XLSX": 0,
    "LIVE_STREAM_METHOD": "auto",
    "LIVE_MODE": "auto",
    "LIVE_PLATFORM_MODES": "{}",
    "LIVE_DOWNLOAD_TIMEOUT": 0,
    "LIVE_MAX_RETRIES": 5,
    "LIVE_WATCHDOG_SECONDS": 60,
    "LIVE_MIN_FREE_MB": 256,
    "LIVE_ESTIMATED_BITRATE_KBPS": 8000,
    "LIVE_DANMAKU_ENABLED": 0,
    "LIVE_DANMAKU_PLATFORMS": "{}",
    "LIVE_DANMAKU_OFFSET_MS": 0,
    "LIVE_DANMAKU_FORMATS": "srt,ass",
    "LIVE_DANMAKU_ANONYMIZE": 0,
    "TASK_MODE": 1,
    "TASK_MAX_PARALLEL": 2,
    "TASK_MIXED_PARALLEL": 1,
    "TASK_LIVE_PARALLEL": 2,
    "TASK_DOWNLOAD_PARALLEL": 1,
    "TASK_DOWNLOAD_SPEED_LIMIT": 0.0,
    "TASK_ORDER": "none",
    "INTERRUPTED_CACHE_LIMIT_GIB": 0,
    "ENABLE_LOG": 1,  # 仅保留旧设置与预设的读写兼容，不控制当前日志。
    "MP3_BITRATE": 320,  # 仅兼容旧配置；音频工具使用本次请求的码率。
    "AUDIO_OUTPUT_FORMAT": "mp3",
    "AUDIO_RECURSIVE": 0,
    "DEL_WAV_AFTER_CONVERT": 0,  # 仅兼容旧配置，不自动启用删除源文件。
    "BILI_MULTIP_POLICY": "all",
    "YOUTUBE_PO_TOKEN_ENABLED": 0,
    "YTDLP_DEFAULT_ARGS": "",
    "RPLAY_AUTH_SOURCE": "none",
    "RPLAY_FIREFOX_PROFILE": "",
    "FANBOX_OPTIONS": "{}",
    "FANBOX_ENABLED": 1,
    "FANBOX_COOKIE_FILE": "",
    "FANBOX_ANONYMOUS": 0,
}

RESOLUTION_OPTIONS = ["best", "2160", "1440", "1080", "720", "480", "360"]
RESOLUTION_LABELS = ["无限制", "4K (2160p)", "2K (1440p)", "1080P", "720P", "480P", "360P"]
CODEC_OPTIONS = ["best", "h264", "av1", "vp9"]
CODEC_LABELS = ["极致画质", "兼容优先(H.264)", "AV1优先", "VP9优先"]
AUDIO_OPTIONS = ["best", "192", "128"]
AUDIO_LABELS = ["最高音质", "均衡(192k)", "最小体积(128k)"]
FORMAT_OPTIONS = ["mp4", "mkv", "webm"]
AUDIO_MODE_OPTIONS = ["0", "1", "2", "3"]
AUDIO_MODE_LABELS = ["不单独处理音频", "分离音画输出", "同时输出音频", "只输出音频"]
AUDIO_FORMAT_OPTIONS = ["m4a", "mp3", "wav"]
HWACCEL_OPTIONS = ["cpu", "h264_nvenc", "h264_qsv", "h264_amf"]
HWACCEL_LABELS = ["CPU软编码", "N卡 NVENC", "Intel QSV", "AMD AMF"]
BROWSER_OPTIONS = ["chrome", "edge", "firefox", "brave", "opera"]
PROXY_TYPE_OPTIONS = ["http", "socks5"]
MP3_BITRATE_OPTIONS = [128, 192, 256, 320]
BILI_POLICY_OPTIONS = ["all", "select"]
LIVE_STREAM_METHOD_OPTIONS = ["auto", "yt-dlp", "bililive-recorder"]
LIVE_STREAM_METHOD_LABELS = ["自动（B站优先录播姬）", "yt-dlp", "BililiveRecorder（仅B站）"]
LIVE_MODE_OPTIONS = ["auto", "catch_up", "live_edge", "wait"]
LIVE_MODE_LABELS = ["自动（推荐）", "追开播（平台支持时）", "从当前时刻", "蹲开播（开播后自动录制）"]
TASK_ORDER_OPTIONS = ["none", "live_first", "download_first"]
TASK_ORDER_LABELS = ["不排序（默认）", "直播录制优先", "下载任务优先"]
SUBTITLE_TYPE_OPTIONS = ["all", "manual", "auto"]

PLATFORM_INFO = [
    {"name": "YouTube", "color": "#FF0000", "domains": ["youtube.com", "youtu.be"]},
    {"name": "Bilibili", "color": "#FB7299", "domains": ["bilibili.com", "b23.tv"]},
    {"name": "Twitch", "color": "#9146FF", "domains": ["twitch.tv"]},
    {"name": "Niconico", "color": "#00A0D1", "domains": ["nicovideo.jp", "nico.ms"]},
    {"name": "Fantia", "color": "#E6399B", "domains": ["fantia.jp"]},
    {"name": "TwitCasting", "color": "#4B4B4D", "domains": ["twitcasting.tv"]},
    {"name": "Twitter", "color": "#1DA1F2", "domains": ["twitter.com", "x.com", "t.co"]},
    {"name": "NicoChannel", "color": "#FF6B35", "domains": ["nicochannel.jp"]},
    {"name": "Rplay", "color": "#F43F5E", "domains": ["rplay.live"]},
    {"name": "Fanbox", "color": "#0096FA", "domains": ["fanbox.cc"]},
]
