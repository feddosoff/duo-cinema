# DuoCinema Launch Post Drafts

Replace `https://YOUR_GITHUB_USERNAME.github.io/duo-cinema/` and `https://github.com/YOUR_GITHUB_USERNAME/duo-cinema` with your real links before posting.

---

## 1. Show HN (Hacker News)

**Title:**
`Show HN: DuoCinema – Open-source Android dual-subtitle player with GPU DLNA burn-in`

**Body:**
Hi HN,

I built DuoCinema because my partner and I speak different native languages, and watching movies on a cheap Chinese LCD projector was surprisingly painful:
- Streaming apps only allow one subtitle language at a time.
- Dual-subtitle browser extensions don't help on a phone casting to a budget DLNA projector that ignores external `.srt` files and drops CJK/Arabic glyphs.
- Downloading two separate subtitle files usually ends with them drifting apart mid-movie (different studio intros, 23.976 vs 24 vs 25 FPS, or dense banter flashing unreadably fast).

DuoCinema is a native Kotlin/Compose Android app (GPL-3.0) that solves this locally on the phone:
- **Any 2 of 20 languages** (`Primary + Secondary`, including CJK and Arabic/Hebrew RTL) plus flexible audio/dubbing track selection.
- **Hybrid human-fansub grafting:** Anchors to container-embedded subtitles or exact OpenSubtitles moviehash, then aligns human fansub tracks onto that reference timeline with piecewise offset/FPS correction and dense-dialogue readability stabilization — instead of falling back blindly to literal machine translation.
- **Hardware GPU DLNA burn-in:** Composites both subtitle lines and an auto-hiding timeline HUD directly onto the decoded video frames via Android `EGL14` + `GLES20` + `MediaCodec` (H.264/AAC MPEG-TS) so any dumb DLNA screen renders crisp dual subtitles smoothly.
- **Clean media model:** Plays local device files (`MKV`/`MP4` + local `.srt`/`.ass`), includes Open-License Blender films for 1-tap testing, and supports the open Stremio Add-on Protocol (`manifest.json`).
- **Privacy/Security:** Zero telemetry, HTTPS-only external policy (`LanOnlyCleartextPolicy`), 128-bit per-session LAN media tokens, and hardware `AndroidKeyStore` AES-256-GCM encryption for optional API keys.

Landing page: https://YOUR_GITHUB_USERNAME.github.io/duo-cinema/
Source & APK: https://github.com/YOUR_GITHUB_USERNAME/duo-cinema

Happy to answer technical questions about Android MediaCodec EGL burn-in, MPEG-TS monotonic clocks, or subtitle alignment edge cases!

---

## 2. Reddit (`r/languagelearning`, `r/androidapps`, `r/projectors`)

**Title:**
`I built a free open-source Android player for watching movies with TWO subtitle languages at once — even on budget projectors & Smart TVs (20 languages, GPL-3.0)`

**Body:**
If you've ever tried watching movies with a partner who speaks another language (or studying a language while keeping your native subtitles underneath), you probably ran into the same walls I did:
1. Almost no mobile player handles **two** subtitle tracks cleanly on a TV/projector.
2. When you load two different `.srt` files, one almost always drifts out of sync by the second half of the movie.
3. Cheap LCD projectors and Smart TVs ignore external `.srt` files or turn Chinese/Japanese/Arabic/Cyrillic subtitles into boxes.

So I open-sourced **DuoCinema** (Android, GPL-3.0, zero ads, zero tracking):
- Pick **any 2 of 20 languages** (top white + bottom amber) and choose **original audio or your preferred dubbing**.
- **Human-fansub sync engine:** Aligns real human fansubs to your exact video timeline (handling FPS drift and fast dialogue so lines stay readable).
- **Real-time GPU subtitle burn-in over DLNA:** Your phone renders both subtitle lines directly into a smooth 1080p/720p stream, so even a \$40 projector displays crisp dual subtitles without installing anything on the projector.
- Works with **local videos + local `.srt`/`.ass`**, includes **1-tap open-license Blender demo movies**, and supports **Stremio-compatible add-ons** (`manifest.json`).

Live preview & download: https://YOUR_GITHUB_USERNAME.github.io/duo-cinema/
GitHub: https://github.com/YOUR_GITHUB_USERNAME/duo-cinema

Would love feedback on which language pairs or TV/projector models you test it on!

---

## 3. 小红书 (Xiaohongshu / RedNote)

**标题:**
`为了和另一半用投影仪看双语字幕电影，我肝了个免费开源安卓App 🎬`

**正文:**
跨国情侣或者用电影学外语的朋友一定懂这种痛：
- 手机投屏到百元/千元投影仪，外挂 `.srt` 字幕根本不显示，或者中文直接乱码；
- 好不容易找了中英两份字幕，看到一半发现两行字幕越差越远、台词一闪而过根本看不清。

干脆自己写了一个完全免费、开源、无广告的安卓播放器 **DuoCinema**：
✅ **20 种语言自由两两组合**（中英、中俄、中日、英西、阿拉伯语等），上方白色主字幕 + 下方琥珀色副字幕
✅ **真人字幕精准对齐**：不是生硬机翻，而是把优质真人字幕精准对齐到影片原时间轴，自动修帧率漂移和密集对话闪烁
✅ **手机 GPU 实时烧录投屏**：直接在手机端把双语字幕渲染进 1080p/720p DLNA 视频流，连不支持外挂字幕的投影仪（包括奇异果TV、Rockchip QuickShare 等）都能直接显示清晰中文字幕，而且划掉 App 后台也不会断播
✅ **支持本地视频/字幕 + 内置开源试看影片 + Stremio 扩展协议**，还能随时切换原声或配音音轨

项目已开源（GPL-3.0），主页和 APK 都在 GitHub（搜索 `DuoCinema` 或看简介链接）。欢迎大家测试不同投影仪型号，有 Bug 直接提 Issue！

`#双语字幕 #投影仪神器 #跨国情侣 #看电影学英语 #开源软件 #安卓宝藏App`
