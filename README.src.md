
<div align="center">

<br><br><br>

<picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/header-banner-dark.png"><img src="assets/readme/header-banner.png" width="900" alt="CELESTE AI DIARY COMPANION BLOG"></picture>

<br><br><br><br><br><br>

<img src="assets/readme/tagline-new.png" width="640" alt="Every step up the mountain is a word in your story.">

<br><br><br><br><br><br>

<img src="assets/readme/tech-stack-celeste.webp" width="760" alt="Tech Stack: Java 17 · Spring Boot 3.2.6 · Vue 3 · Redis · MyBatis-Plus">
</div>

<p align="center"><b>A Celeste-inspired AI diary companion &amp; blog</b> — write privately with Madeline, then publish only the parts you want to share.<br>
<a href="https://instapix.icu">Live demo</a> · <a href="https://www.bilibili.com/video/BV13QYT64EDX/">3-min demo video</a> · <a href="https://github.com/melinhades/Celeste-AI-Diary-Companion-Blog">Source</a> · <a href="blog-ui/promo.html">中文介绍页</a><br>
Java 17 · Spring Boot 3.2.6 · Vue 3 · Redis · MyBatis-Plus · RAG (MySQL / Milvus) · SSE</p>

---

## 🌐 Quick Links

| 🚀 Live Demo | 🎥 Demo Video | 📚 Docs |
|:---:|:---:|:---:|
| [**instapix.icu**](https://instapix.icu) | [**Bilibili**](https://www.bilibili.com/video/BV13QYT64EDX/) | [Contributing](CONTRIBUTING.md) · [Troubleshooting](TROUBLESHOOTING.md) |

> 🌤️ **Deployment Stack**: Frontend → Cloudflare Pages · Backend → Render (Docker) · Database → TiDB Cloud (Starter Free)

---

## <img src="assets/readme/icons/journal.png"> Table of Contents

- <img src="assets/readme/icons/vision.png" height="27"> [The Vision](#the-vision)
- <img src="assets/readme/icons/core-features.png" height="27"> [Core Features](#core-features)
- [🖼️ Screenshots Gallery](#️-screenshots-gallery)
- [🪶 Golden Feather System](#-golden-feather-system)
- [🪞 Dream Mirror & Badeline](#dream-mirror--badeline)
- [🏗️ System Architecture](#️-system-architecture)
- [📁 Project Structure](#-project-structure)
- [🚀 Quick Start](#-quick-start)
- [⚙️ Configuration Deep-Dive](#️-configuration-deep-dive)
- [🎯 Core Features Explained](#-core-features-explained)
- [📚 Technical Deep-Dive](#-technical-deep-dive)
- [🧪 Testing & Quality](#-testing--quality)
- [📦 Deployment Guide](#-deployment-guide)
- [🤝 Contribution Guide](#-contribution-guide)
- [❓ FAQ & Troubleshooting](#-faq--troubleshooting)
- [📈 Roadmap](#-roadmap)
- [📄 License & Acknowledgments](#-license--acknowledgments)

---

## <img src="assets/readme/icons/vision.png"> The Vision

> *In Celeste, Madeline climbs a mountain to confront her anxiety.*
> *Here, you climb your own mountain — one diary entry at a time.*

The **Celeste AI Diary Companion Blog** is a dual-platform system that merges **private AI-assisted diary writing** with **optional public blog sharing**. Inspired by the indie masterpiece *Celeste* (Extremely OK Games), every pixel, sound, and interaction is themed around Madeline's journey to the summit.

Write your diaries here, and **Madeline** — warm, sincere, delicate — will be your constant climbing companion: offering writing feedback, proactive check-ins, cozy chats, feather-breathing gameplay, daily postcards, and bookshelf snapshots. In the dream world behind the bookshelf lives **Badeline** — your sharp-tongued shadow self: shatter the mirror to summon her, talk through the night, and open the crystal **Heart Door**. The tsundere innkeeper **Oshiro** permanently resides in the shop.

This dual-platform flow creates meaning: **intimate personal reflections in the diary can evolve into thoughtful blog entries** when you choose to share your insights with the world.

> ⚠️ **Note**: This project runs on **free-tier services** (Render + TiDB Cloud + Upstash). Due to resource limits and cold-start sleep, the live experience may be **slower** than the demo video. Your patience is appreciated — every summit takes time. 🏔️

---

## <img src="assets/readme/icons/core-features.png"> Core Features


| 🏷️ | Feature | Description | Status |
|:---:|---------|-------------|:---:|
| <img src="assets/readme/icons/ai-roundtable.png" height="56"> | **AI Roundtable** | Madeline, Theo, Granny, Badeline & Oshiro debate your topic until consensus — SSE streamed, idempotent reconnect, observe/participate modes, anti-repetition prompts, rate-limit guarded | ✅ |
| <img src="assets/readme/icons/ai-companionship.gif" height="56"> | **AI Companionship** | Madeline provides intelligent, emotionally-aware interactions (7 emotion states) | ✅ |
| <img src="assets/readme/icons/memory-system.png" height="56"> | **Memory System** | Daily postcards & monthly snapshot reflections (RAG-powered) | ✅ |
| <img src="assets/readme/icons/golden-feather.gif" height="40"> | **Feather Breathing Game** | Physics-based falling feather for anxiety relief | ✅ |
| <img src="assets/readme/icons/strawberry.png" height="56"> | **Strawberry Economy** | Earn 🍓 through writing, spend in Oshiro's shop | ✅ |
| <img src="assets/readme/icons/badeline-spin.gif" height="56"> | **Badeline Night Talk** | Shatter the mirror to summon your shadow self; 15 emotion portraits + emotion-driven voice sfx | ✅ |
| <img src="assets/readme/icons/campfire.gif" height="56"> | **Dream World** | Snow-night campfire & mirror room with smooth cinematic camera pan | ✅ |
| <img src="assets/readme/icons/berryos-desktop.gif" height="56"> | **BerryOS Desktop** | Simulated retro OS: desktop icons, taskbar, clock, strawberry Start menu, cassette.exe ambience deck | ✅ |
| <img src="assets/readme/icons/monthly-ppt.png" height="56"> | **Diary PPT Player** | Diary-triggered 「topic 与我」slideshow: recurring-worry detection → 6-page deck from your own diary text (AI optional, local fallback), cube/dissolve/spin 3D transitions & BGM | ✅ |
| <img src="assets/readme/icons/madeline-sing.gif" height="56"> | **Madeline Sings** | Click the payphone on a snow night to hear her sing | ✅ |
| 💬 | **Realtime Chatroom** | SSE live chat (header Chat → 铭记·山间聊天室), online badge, emoji stickers; `messages.html` retains the like/comment notification feed | ✅ |
| <img src="assets/readme/icons/analytics.png" height="56"> | **Analytics** | Emotion tracking, writing insights & engagement metrics | 🔄 |
| <img src="assets/readme/icons/lock.png" height="56"> | **Security Hardened** | BCrypt, JWT env-config, bounded pools, magic-number uploads | ✅ |
| 📈 | **Observability Ready** | Actuator + Prometheus metrics, full-link TraceId, AI health probe | ✅ |

---

## <img src="assets/readme/icons/gallery-cassette.png"> Screenshots Gallery

### 🔐 Login — *"This is Madeline. Let's climb together."*

<p align="center">
  <img src="docs/screenshots/login.png" alt="Login Page" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

The gateway to your climbing journey — a parchment-textured card floats on a starry night sky, Madeline's avatar greets you at the top.

### <img src="assets/readme/icons/index-start.png"> Index — *Where your reflections become stories worth sharing.*

<p align="center">
  <img src="docs/screenshots/index.png" alt="Blog Index" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

The public blog hub — elegant dark cards with metadata, category filters (`All` / `Tech` / `Life` / `Study`), search bar, **Popular** posts and **Tags** cloud.

### <img src="assets/readme/icons/journal.png"> Diary — *Every word has warmth, every day has meaning.*

<p align="center">
  <img src="docs/screenshots/diary.png" alt="Diary Page" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

The heart of the app — a postcard-style diary reader where Madeline presents your past entries as mailed letters (stamps & postmarks included), with real-time companionship in a Celeste dialogue box.

### 🌟 My Space — *Your personal summit — every step counted.*

<p align="center">
  <img src="docs/screenshots/namespace.png" alt="My Space" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A character-themed profile dashboard against Celeste's rocky backdrop — ticket-card with collected stickers, and a stats panel tracking **strawberry** 🍓, **cassette** 📼, and **feather** 🪶 balances.

### ✍️ Write — *From private thoughts to public stories — one Publish away.*

<p align="center">
  <img src="docs/screenshots/write.png" alt="Write Article" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A full Markdown editor under a dreamy purple twilight sky — toolbar supports rich formatting plus **Madeline** refs, **润色/Polish** (AI refinement), and **生成文章/Generate**.

### 🏪 Shop — *Oshiro's Strawberry Inn — the tsundere innkeeper awaits.*

<p align="center">
  <img src="docs/screenshots/shop.png" alt="Oshiro Shop" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

Oshiro's cozy inn — pixel-perfect Celeste interior with purple curtains, campfire chimneys curling smoke, and the sharp-tongued innkeeper herself. Spend your 🍓 strawberries on decorations, chat with Oshiro, and explore the resort.

### 💻 BerryOS — *A retro desktop inside the mountain — files, clock, and a strawberry Start button.*

<p align="center">
  <img src="docs/screenshots/berryos.png" alt="BerryOS Desktop" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A fully simulated retro operating system. Double-click **我的大山** to return to the blog, open **凌波微步与我.ppt** (regenerated from your latest diary worry when one is detected, otherwise a preset deck), launch **cassette.exe** for ambience mixing, or empty the **回收站** — complete with a taskbar, live clock, custom bird cursor, and a strawberry BerryOS Start menu.

### 📊 Diary PPT Player — *Your worry becomes a 6-page 「topic 与我」deck — cube, dissolve, and spin transitions.*

<p align="center">
  <img src="docs/screenshots/berryos-ppt.png" alt="Diary PPT" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

Double-click the PPT icon on BerryOS: a splash expands from the icon, BGM kicks in, and the slideshow plays with **cube / dissolve / spin** 3D transitions, pixel typewriter text, and per-slide sound effects. Click or use arrow keys to page through; Esc exits. Slides are built in the browser from your diary text around the currently detected worry (AI is optional with a local fallback), so each deck reflects the diary you actually wrote.

### 🌃 Internet Cafe — *Neon signs flicker; step inside the dome.*

<p align="center">
  <img src="docs/screenshots/internet-cafe.png" alt="Internet Cafe" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A starry Celeste street scene: Madeline waits by the parked car while a **15-frame neon-sign animation** flickers above the dome entrance, surrounded by drifting sparkle particles that cover the full screen. Click the building — the exterior surface fades away to reveal the interior layered beneath, the environment dims smoothly, and the camera pushes in.

### ☎️ Madeline Sings at the Payphone — *Pick up the receiver; listen to her sing.*

<p align="center">
  <img src="docs/screenshots/payphone.png" alt="Madeline Singing Payphone" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A quiet snow-night scene under glowing pixel stars. Click the payphone: the receiver lifts, and Madeline sings a song that plays exactly once and rests on its final frame.

### 💬 Realtime Chatroom — *The mountain talks back — live, together.*

<p align="center">
  <img src="docs/screenshots/realtime-chat.png" alt="Realtime Chatroom" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A Server-Sent-Events (SSE) live chatroom. The header Chat entry is **铭记·山间聊天室** (`celeste-farewell-remembered-demo.html`), a single chat panel that reuses `messages.js`; `messages.html` still exists as the older two-pane **山间聊天** + **notify** (like/comment feed) layout shown in this screenshot. Self/other message bubbles, a live **online-presence badge**, a typing indicator, and a pixel-sticker emoji panel. Messages are broadcast to all connected clients in real time; the notification column surfaces likes and comments on your writing as they happen.

### 🐦 AI Roundtable — *Five Celeste souls at the table, debating until consensus.*

<p align="center">
  <img src="docs/screenshots/roundtable.png" alt="AI Roundtable" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

The most fully-realized feature. Bring any dilemma to the table and **Madeline, Theo, Granny, Badeline and Oshiro** discuss it — SSE-streamed dialogue with animated portrait frames, emotion-driven voice blips, and a bird host who flies between seats and grows restless as the debate heats up. Jump in anytime as yourself (**interject**), or call on a character directly; rounds continue until the AI judge scores consensus, then the meeting closes with a final review and action items.

**Reliability & UX engineering under the hood:**

- **One meeting, one engine run** — the SSE endpoint is idempotent: reconnecting on the same topic reuses the live session (same user + topic + RUNNING + within 2h) instead of replaying the whole debate; the engine itself is guarded by a CAS single-start gate
- **Connection generations + reconnect grace** — stale connections can't kill a reconnected owner, and a 3-second grace window buffers events while the browser retries, so no speech is lost or duplicated
- **Observe / participate modes** — anyone can watch a live meeting (`observe/{id}` replays the transcript then tails live events); the owner gets a one-click **switch-to-participate** button that reattaches to the same session
- **Anti-repetition, topic-first prompts** — slim persona prompts (~150 chars each) plus 8 overriding common rules: every turn must add new progress, restating others' views ≤10 chars, no in-character plot digressions, 1–3 sentences
- **Upstream rate-limit protection** — global minimum request interval (100ms in the shipped config, env-overridable; 800ms code fallback) across all AI calls, plus exponential-backoff retries on HTTP 429
- Double-click the stage for fullscreen; the consensus panel tracks 2–4 points of agreement and 1–3 disagreements per meeting

---

## <img src="assets/readme/icons/flyfeather.gif"> Golden Feather System

<p align="center">
  <img src="docs/screenshots/feather-game.png" alt="Golden Feather" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

A dual-core healing module inspired by *Celeste*: **Reflective Journaling** + **Anxiety Relief**.

| Module | How it works |
|:---:|---------|
| 📝 **Reflective Journaling** | Write scattered thoughts freely — Madeline listens warmly to untangle your mind. |
| 🌬️ **Anxiety Relief** | Follow the physics-based falling feather to breathe deeply and cool down when anxiety hits. |

**🎯 Workflow:** `Awareness (Write)` ➔ `Relief (Breathe)` ➔ `Reward (Get Feather)` ➔ `Restart`

> *Let every reflection be heard, and every anxiety find an exit.*

---

### 🌙 Dream Scene — *Behind the bookshelf — snow night, aurora, and a sleeping Madeline.*

<p align="center">
  <img src="docs/screenshots/dream.png" alt="Dream Snow Night" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

Enter the dream world by clicking the campfire behind the bookshelf. Madeline sleeps by the flickering flames while the **aurora** dances above — golden feather transformation balls float in the sky for reflective journaling. A cinematic camera pan carries you into the mirror room.

### 🪞 Mirror Room — *Purple space, shattered glass, and the shadow within.*

<p align="center">
  <img src="docs/screenshots/mirror.png" alt="Mirror Room" width="760" style="border-radius:10px; box-shadow:0 4px 20px rgba(0,0,0,0.4);">
</p>

The camera slides into a purple-brick mirror room. A **framed mirror** stands at the center — click it to shatter the glass, summon **Badeline**, and start your night talk. Crystalline particles drift through the void; a crystal **Heart Door** awaits behind you.

---

## <img src="assets/readme/icons/dream-mirror-spin.gif"> Dream Mirror & Badeline

Behind the bookshelf lies a **two-part dream world** — a snow-night campfire on the left and a purple mirror room on the right, joined by a cinematic one-viewport camera pan. Click the mirror to **shatter it** and summon **Badeline**, the part of you that is sharp, honest, and over-protective.

| 🎮 | Element | How it works |
|:---:|---------|--------------|
| 🌙 | **Dream Scene** | Snow-night campfire + mirror room on a 200vw stage; smooth horizontal camera pan |
| 🪞 | **Mirror Shatter** | Click to crack & shatter (WebAudio sfx); the break persists across visits |
| 🎭 | **15 Emotion Portraits** | AI tags each line with one of 15 states; frame-by-frame pixel portrait animation |
| 🔊 | **Emotion Voice SFX** | Real voice samples matched to emotion (see below) |
| 🚶 | **Free-roam Behavior Tree** | Badeline wanders, looks up, sleeps, plays dead — with idle/move state machine |
| 💎 | **Crystal Heart Door** | White flash → door splits → star-dust burst → crystal-heart ceremony |

### 🔊 Emotion-driven Voice System

A dedicated utility [`badeline-voice.js`](blog-ui/js/badeline-voice.js) (`window.BadelineVoice`) plays real voice samples, keeping the same style/pacing as Madeline's voice in the diary page:

- **Emotion map** is built from the folder names under `badeline-sounds/` — 10 loopable emotions (`normal`, `angry`, `concerned`, `freak`, `scoff`, `serious`, `skeptical`, `upset`, `worried`, `yell`)
- **`pre` + `abcabc` loop**: each sentence opens with the `per` (pre) sample, then cycles `mid_A → mid_B → mid_C`, each step randomly picking one of 10 numbered clips
- **Playback rate & volume** shift per emotion; the typewriter triggers one blip every 3 characters — identical pacing to Madeline
- **`sad_solo`**: a single standalone clip on its own channel, triggered **only** when the AI detects the special deep-sorrow emotion (`sad`); it never enters the loop

> 🎙️ *Audio unlocks after your first click/keypress (browser autoplay policy).*

---

## 🛡️ Disclaimer

This project is an **unofficial, non-commercial fan project** for learning and exchange only.
Celeste-related art, characters, music, and fonts belong to **Extremely OK Games (Maddy Makes Games)**.
If the copyright holder requests removal, relevant content will be removed immediately.

---

## 🏗️ System Architecture

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                        CELESTE BLOG ECOSYSTEM                              │
├─────────────────────────────────────────────────────────────────────────────┤
│                                                                             │
│  ┌──────────────────┐      ┌──────────────────┐      ┌──────────────────┐  │
│  │   blog-ui/       │      │   blog-api/      │      │  blog-admin/     │  │
│  │  (Frontend)      │◄────►│  (Core API)      │◄────►│  (Admin Panel)   │  │
│  │  Vue 3 (global)  │ REST │  Spring Boot     │      │  Spring Boot +   │  │
│  │  CSS/JS          │      │  3.2.6 + MP      │      │  Spring Security │  │
│  │  Port: 8080      │      │  Port: 8888      │      │  Port: 8889      │  │
│  └──────────────────┘      └────────┬─────────┘      └──────────────────┘  │
│                                     │                                      │
│                    ┌────────────────┼────────────────┐                     │
│                    │                │                │                     │
│              ┌─────▼─────┐    ┌─────▼─────┐    ┌─────▼─────┐             │
│              │  MySQL    │    │   Redis   │    │ SiliconFlow│             │
│              │  (blog)   │    │  (Cache/  │    │ (Qwen2.5 + │             │
│              │  :3306    │    │  Session/ │    │  bge-m3)   │             │
│              │           │    │  Token)   │    │  AI Gateway│             │
│              └───────────┘    └───────────┘    └─────────────┘             │
│                                                                             │
└─────────────────────────────────────────────────────────────────────────────┘
```

### Tech Stack Summary

| Layer | Technology | Version | Purpose |
|-------|------------|---------|---------|
| Language | Java | 17 LTS | Type-safe, performant backend |
| Framework | Spring Boot | 3.2.6 | Convention-over-configuration |
| ORM | MyBatis-Plus | 3.5.11 | Enhanced MyBatis with CRUD, pagination |
| Security | Spring Security + JWT | 6.x / 0.11.5 | Stateless auth, BCrypt passwords |
| Cache/Session | Redis + Lettuce | 6.x | Distributed cache, token store |
| AI Gateway | SiliconFlow | — | Qwen2.5-7B (chat), bge-m3 (embedding) |
| Database | MySQL | 5.7+/8.0 | Primary persistence |
| Monitoring | Actuator + Micrometer + Prometheus | 3.2.x / 1.12+ | Metrics, health checks |
| Build | Maven | 3.6+ | Multi-module build |
| Frontend | Vue 3 (global build) | 3.x | Zero-build, reactive data binding, component reuse; `js/vue.global.prod.js` locally, CDN on the key-setup pages |
| Fonts | Renogare + CelesteZH | — | Pixel-perfect Celeste aesthetic |

> Image storage: Cloudflare R2 (S3-compatible) when `r2.enabled=true`; otherwise uploads fall back to the database. The Qiniu SDK/config is retained but no longer used by the upload path.

---

## 📁 Project Structure

```
blog/
├── pom.xml                              # Parent POM (dependency management)
├── README.md                            # This file
├── CONTRIBUTING.md                      # Contribution guidelines
├── LICENSE                              # MIT License
├── TROUBLESHOOTING.md                   # Detailed troubleshooting guide
├── blog-api/                            # Core backend module
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/mszlu/blog/
│       │   ├── config/                  # Configuration classes
│       │   │   ├── ThreadPoolConfig.java     # Bounded async executor
│       │   │   ├── WebMVCConfig.java         # CORS, interceptors
│       │   │   └── MybatisPlusConfig.java    # MP plugins, ID generator
│       │   ├── controller/              # REST endpoints
│       │   │   ├── AgentController.java     # Madeline tool-calling agent SSE (step/emotion/delta)
│       │   │   ├── ArticleController.java    # Blog articles
│       │   │   ├── CategoryController.java   # Categories
│       │   │   ├── ChatController.java       # AI chat
│       │   │   ├── CommentsController.java   # Comments
│       │   │   ├── DiaryController.java      # Diary entries
│       │   │   ├── FeatherController.java    # Feather game
│       │   │   ├── ImageController.java      # Image serving (R2 → DB fallback)
│       │   │   ├── LikeController.java       # Likes
│       │   │   ├── LoginController.java      # Auth (JWT)
│       │   │   ├── LogoutController.java     # Logout
│       │   │   ├── MemoryController.java     # RAG memory
│       │   │   ├── NotificationController.java # Notifications
│       │   │   ├── PersonaController.java    # AI personas
│       │   │   ├── ProactiveController.java    # Proactive AI
│       │   │   ├── RealtimeChatController.java # SSE live chatroom (stream/send/history/typing)
│       │   │   ├── RegisterController.java     # Registration
│       │   │   ├── RoundtableController.java   # AI roundtable SSE (stream/observe/interject/stop)
│       │   │   ├── TagsController.java       # Tags
│       │   │   ├── UploadController.java     # File upload (magic-number validated, R2 → DB)
│       │   │   └── UserController.java       # User profile
│       │   ├── dao/
│       │   │   ├── mapper/                # MyBatis mappers
│       │   │   ├── pojo/                  # Entity classes
│       │   │   └── dos/                   # Data objects for complex queries
│       │   ├── handler/
│       │   │   ├── AllExceptionHandler.java    # Global exception handling
│       │   │   └── LoginIntercepter.java       # JWT auth interceptor
│       │   ├── impl/                    # Service implementations
│       │   ├── service/                 # Service interfaces
│       │   │       ├── ai/
│       │   │       │   ├── AiClient.java           # Qwen2.5 client (JSON mode, throttle, 429 retry, circuit breaker)
│       │   │       │   ├── PromptBuilder.java      # Centralized prompt engineering
│       │   │       │   ├── madeline/               # Tool-calling agent for diary chat
│       │   │       │   │   ├── MadelineAgentEngine.java  # 6-step tool loop + SSE events
│       │   │       │   │   └── PolishTextTool.java       # 润色/Polish tool
│       │   │       │   └── roundtable/             # AI roundtable engine
│       │   │       │       ├── RoundtableSession.java    # Session state, CAS start gate, owner generation
│       │   │       │       ├── RoundtableEngine.java     # Turn loop, chunked SSE push, reconnect grace
│       │   │       │       ├── RoundtablePersonas.java   # Slim topic-first persona prompts + common rules
│       │   │       │       ├── SessionBus.java           # Per-subscriber SSE emitter fan-out
│       │   │       │       ├── ConsensusTracker.java     # Agreement/disagreement extraction
│       │   │       │       ├── TurnScheduler.java        # Next-speaker selection
│       │   │       │       ├── RosterBuilder.java        # Character roster assembly
│       │   │       │       ├── RoundtableTopicService.java # Topic suggestions & parsing
│       │   │       │       └── RoundtableHistoryService.java # Meeting history
│       │   │       ├── diarychat/                  # Emotion extraction, intent classifier, persona checker
│       │   ├── utils/
│       │   │   ├── JWTUtils.java               # JWT create/verify (env-configurable)
│       │   │   ├── R2Utils.java                # Cloudflare R2 (S3) storage + DB fallback
│       │   │   └── UserThreadLocal.java        # Thread-local user context
│       │   ├── vo/                      # View objects (API contracts)
│       │   └── common/
│       │       ├── aop/                        # Method-level audit logging
│       │       └── cache/                      # Redis caching AOP
│       └── resources/
│           ├── application.properties        # Dev config
│           ├── application-prod.yml          # Production config (HikariCP, security headers)
│           └── log4j2-spring.xml              # Console log pattern with TraceId from MDC
├── blog-admin/                          # Admin backend module
│   └── src/main/java/com/mszlu/blog/admin/
│       ├── config/SecurityConfig.java         # Spring Security form login + RBAC
│       ├── controller/                        # Admin endpoints
│       ├── service/AuthService.java           # URL-level permission check
│       └── ...
└── blog-ui/                             # Frontend static assets
    ├── index.html                       # Blog index
    ├── diary.html                       # Diary main page
    ├── berryos.html                     # BerryOS retro desktop + diary-driven PPT player
    ├── internet_cafe.html               # Internet Cafe scene: neon animation & interior reveal
    ├── payphone.html                    # Snow-night payphone: Madeline sings
    ├── messages.html                    # Legacy two-pane chat + notify page (reuses messages.js)
    ├── celeste-farewell-remembered-demo.html # Current Chat entry: 铭记·山间聊天室 (reuses messages.js)
    ├── cassette.html                    # BerryOS cassette.exe ambience mixer
    ├── api-key-setup-enhanced.html      # Per-user AI API key setup & test
    ├── roundtable.html                  # Character roundtable with voices
    ├── write.html                       # Writing editor (Markdown + AI tools)
    ├── shelf.html                       # Dream world: Heart Door & Badeline
    ├── shop.html                        # Oshiro Inn (strawberry economy)
    ├── me.html                          # Personal space
    ├── archives.html / article.html     # Blog archives & detail
    ├── login.html / register.html       # Auth pages
    ├── badeline-sounds/                 # Badeline voice clips (10 emotions + sad_solo)
    └── css/  js/  celeste-gui/  celeste-sounds/  celeste-font-en/ ...
```

---

## 🚀 Quick Start

### Prerequisites

- **Java 17+** (JDK 17 LTS recommended)
- **Maven 3.6+**
- **MySQL 5.7+ / 8.0**
- **Redis 6+** (caching & token storage)
- **SiliconFlow API Key** (Qwen2.5 & bge-m3)
- **Node.js 18+** (optional, for frontend dev server)

### 1. Clone & Configure

```bash
git clone <repository-url>
cd blog

# Create database
mysql -u root -p -e "CREATE DATABASE blog CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
```

### 2. Environment Variables

Create `.env` or export in shell:

```bash
# === Security (MUST CHANGE IN PROD) ===
export JWT_SECRET="$(openssl rand -base64 48)"
export MYSQL_PASSWORD="your_strong_db_password"
export REDIS_PASSWORD="your_redis_password"

# === External Services ===
# Optional: Cloudflare R2 image storage (DB fallback when disabled)
export R2_ENABLED="false"
export R2_ENDPOINT="https://<account-id>.r2.cloudflarestorage.com"
export R2_BUCKET="your_bucket"
export R2_ACCESS_KEY_ID="your_r2_ak"
export R2_SECRET_ACCESS_KEY="your_r2_sk"
export AI_API_KEY="your_siliconflow_api_key"
export AI_BASE_URL="https://api.siliconflow.cn/v1"
export AI_MODEL="Qwen/Qwen2.5-7B-Instruct"
export AI_EMBEDDING_MODEL="BAAI/bge-m3"

# === Database (if not localhost) ===
export MYSQL_HOST="your_mysql_host"
export MYSQL_PORT="3306"
export MYSQL_USERNAME="root"
export REDIS_HOST="your_redis_host"
export REDIS_PORT="6379"
```

> **Development**: `application.properties` has defaults; only `JWT_SECRET` is mandatory to override.

### 3. Build & Run Backend

```bash
# From project root
mvn clean install -DskipTests

# Run API module (port 8888)
cd blog-api
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

### 4. Run Admin (Optional)

```bash
cd ../blog-admin
mvn spring-boot:run -Dspring-boot.run.profiles=dev   # Port 8889
```

### 5. Serve Frontend

```bash
cd ../blog-ui
python3 -m http.server 8080        # Option A: Python (simplest)
# npx serve .                      # Option B: Node.js
```

### 6. Access

| Page | URL |
|------|-----|
| Blog Home | http://localhost:8080/index.html |
| Diary | http://localhost:8080/diary.html |
| Write | http://localhost:8080/write.html |
| Bookshelf | http://localhost:8080/shelf.html |
| Shop (Oshiro) | http://localhost:8080/shop.html |
| My Space | http://localhost:8080/me.html |
| Archives | http://localhost:8080/archives.html |
| Login | http://localhost:8080/login.html |
| Admin Panel | http://localhost:8889/login.html |
| Actuator Health | http://localhost:8888/actuator/health |
| Prometheus Metrics | http://localhost:8888/actuator/prometheus |

---

## <img src="assets/readme/icons/options.png"> Configuration Deep-Dive

### Core Config (`blog-api/src/main/resources/application.properties`)

```properties
# Server
server.port=8888
spring.application.name=mszlu_blog
spring.profiles.active=dev

# Database
spring.datasource.url=jdbc:mysql://localhost:3306/blog?useUnicode=true&characterEncoding=UTF-8&serverTimeZone=UTC
spring.datasource.username=root
spring.datasource.password=1234
spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver

# MyBatis-Plus
mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.stdout.StdOutImpl
mybatis-plus.global-config.db-config.table-prefix=ms_
mybatis-plus.mapper-locations=classpath*:com/mszlu/blog/dao/mapper/**/*.xml

# Upload limits
spring.servlet.multipart.max-request-size=20MB
spring.servlet.multipart.max-file-size=8MB

# Legacy Qiniu SDK config (retained, not used by the upload path)
qiniu.accessKey=your-access-key
qiniu.accessSecretKey=your-secret-key

# Cloudflare R2 image storage (S3-compatible; DB fallback when off/incomplete)
r2.enabled=${R2_ENABLED:false}
r2.endpoint=${R2_ENDPOINT:}
r2.bucket=${R2_BUCKET:}
r2.access-key-id=${R2_ACCESS_KEY_ID:}
r2.secret-access-key=${R2_SECRET_ACCESS_KEY:}
r2.region=${R2_REGION:auto}
r2.key-prefix=${R2_KEY_PREFIX:images/}

# AI (SiliconFlow)
ai.base-url=${AI_BASE_URL:https://api.siliconflow.cn/v1}
ai.api-key=${AI_API_KEY:your-api-key}
ai.model=${AI_MODEL:Qwen/Qwen2.5-7B-Instruct}
ai.embedding-model=${AI_EMBEDDING_MODEL:BAAI/bge-m3}
ai.connect-timeout=10000        # connect timeout (ms)
ai.read-timeout=30000           # read timeout (ms)
# AI resilience: throttle, 429 backoff, circuit breaker
ai.min-interval-ms=${AI_MIN_INTERVAL_MS:100}  # min gap between AI requests
ai.rate-limit.retries=3         # code default on HTTP 429 (key not in file)
ai.rate-limit.backoff-ms=2000   # exponential base: 2s, 4s, 8s (code default)
ai.max-retries=1                # retries for 5xx / timeout
ai.circuit.failure-threshold=5  # consecutive failures before opening
ai.circuit.open-duration=30000  # open circuit cooldown (ms)

# JWT (env-configurable)
jwt.secret=${JWT_SECRET:MszluBlogJwtSecretKey2026AbcXyz789}
jwt.expiration=2592000000

# Actuator & Prometheus
management.endpoints.web.exposure.include=health,info,prometheus,metrics
management.endpoint.health.show-details=always
management.prometheus.metrics.export.enabled=true
```

### Production Config (`application-prod.yml`) — Key Hardening

```yaml
spring:
  datasource:
    hikari:
      maximum-pool-size: 20
      minimum-idle: 5
      keepalive-time: 30000
      idle-timeout: 60000
      max-lifetime: 600000
      connection-timeout: 30000
      pool-name: BlogHikariCP
  data:
    redis:
      ssl: { enabled: ${REDIS_SSL:true} }
      lettuce:
        pool:
          max-active: 20
          max-idle: 10
          min-idle: 2
          max-wait: 2000ms
      timeout: 3000ms

server:
  headers:
    x-content-type-options: nosniff
    x-frame-options: DENY
    x-xss-protection: "1; mode=block"

springdoc:
  api-docs: { enabled: false }
  swagger-ui: { enabled: false }

logging:
  level: { root: INFO, com.mszlu.blog: INFO }
  file: { name: logs/blog-api.log, max-size: 100MB, max-history: 30 }
```

---

## 🎯 Core Features Explained

### 1. AI Companionship System

**Madeline** (Qwen2.5-7B) — Warm, sincere, delicate personality:
- **Real-time chat** with streaming responses
- **Emotion analysis**: 7 valid states (default, cute, anxious, unhappy, surprised, resentful, speechless)
- **Proactive care**: Daily 9:30 AM check-in via `ThreadService` + cron
- **JSON mode**: Structured output `{reply, emotion, suggestions[]}`

**Oshiro** (Tsundere innkeeper) — Shop page exclusive, with `PromptBuilder.oshiroChat` and strawberry economy interactions.

**Badeline** (Shadow self) — Dream world behind the bookshelf:
- **Summon**: shatter the mirror (`/diary/badeline-chat`); the broken state persists and can be refreshed by the dream-mode reroll
- **15-state emotion system**: the AI prefixes each reply with `[emotion:xxx]`, driving both pixel portraits and the voice sfx
- **Night talk**: `/diary/dream-night-talk` lets her read and respond to a specific dream
- **Voice sfx**: the `badeline-voice.js` utility maps emotions to real clips (`pre+abcabc` loop, plus the one-shot `sad_solo`)

**RAG Memory** (bge-m3 embeddings):
- `MemoryServiceImpl.searchContext()` — Semantic search over diary history
- `ContextChunk{source, text, label, relevanceScore}` augmenting prompts
- Lazy-fill monthly snapshots via `snapReflect()`

### 2. Diary & Blog Flow

```
┌─────────────┐     ┌─────────────┐     ┌─────────────┐
│  Write      │────►│  Diary      │────►│  Publish    │
│  (Private)  │     │  (Saved)    │     │  (Public)   │
└─────────────┘     └─────────────┘     └─────────────┘
                           │                    │
                    ┌──────▼──────┐       ┌──────▼──────┐
                    │  AI Feedback│       │  Blog Feed  │
                    │  + Emotion  │       │  + Comments │
                    └─────────────┘       └─────────────┘
```

- **Diary**: Rich text, auto-save, emotion tagging, AI feedback during writing
- **Blog**: Markdown editor, categories, tags, cover images, SEO-friendly URLs
- **One-click publish**: Select diary entries → transform → blog post

### 3. Memory & Review System

| Feature | Trigger | Output |
|---------|---------|--------|
| Daily Postcard | 1+ entries/day | AI-generated visual postcard with stamp |
| Monthly Snapshot | ≥3 entries/7d OR ≥8 entries/30d | Madeline reflection + emotion timeline |
| Bookshelf View | On-demand | Card gallery of snapshots, exportable |

### 4. Interactive Elements

- **Feather Breathing Game**: Physics-based (gravity, wind, collision), precision landing scoring, `feather-landed` custom event
- **Strawberry Economy**: Earn 🍓 by writing, spend in Oshiro's shop for themes/decorations
- **Pixel Avatars**: data-driven Madeline avatar (move / fun / sit / sleep / wake / fall animations) with spatial audio

### 5. Security Hardening

| Area | Implementation |
|------|----------------|
| **Password Storage** | BCrypt (via `BCryptPasswordEncoder`) |
| **JWT Secret** | Externalized to `JWT_SECRET` env var, supports rotation |
| **Token Expiry** | 30 days (configurable via `jwt.expiration`) |
| **Thread Pool** | Bounded queue (1000), `CallerRunsPolicy` rejection |
| **File Upload** | Extension + MIME type + Magic number validation |
| **Dependencies** | Fastjson 1.2.83 (CVE fixes), MyBatis-Plus unified |
| **Observability** | Actuator health/info/prometheus, Prometheus export |

### 6. AI Roundtable Engine

A five-character multi-agent debate over SSE, in `service/ai/roundtable/`.

**Endpoints** (`RoundtableController`, base path `/roundtable`):

| Method & Path | Role |
|---|---|
| GET `stream` | Owner's live channel (SSE). Idempotent — same user + topic + a RUNNING session under 2h reuses it; a reconnect attaches without replaying or restarting |
| GET `observe/{id}` | Spectator channel — replays the transcript (`replay:true` events), then tails live events; meta carries `isOwner` so the UI can offer mode switching |
| GET `live` | Live meeting list for the lobby |
| GET `suggestions` | AI-generated topic suggestions |
| POST `{id}/interject` | Owner interjection, drained into the debate at the next turn boundary |
| POST `{id}/stop` | End the meeting and produce the final summary card |

Also exposed: `GET /roundtable/history` (owner's meeting history, optional `limit`) and `DELETE /roundtable/history/{id}`.

**Session & connection model:**

- `RoundtableSession.tryStartEngine()` is a CAS gate — the engine runs at most once per session even if the endpoint is hit repeatedly
- `attachOwner()/detachOwner(gen)` use connection generations so a stale connection's error callback can't kill a freshly reconnected owner
- `RoundtableEngine.sendEvent()` is the single fan-out exit: if any subscriber's write fails, it waits a 3-second reconnect grace, replays the buffered event on recovery, and only terminates the run if the owner is truly gone
- Speech is pushed as incremental chunks (~8 chars / 24ms); the frontend buffers them and renders at its own natural typing pace (30–52ms/char, 160–460ms pauses), decoupling network cadence from playback

**Prompt discipline** (`RoundtablePersonas`): each persona is a slim ~150-char brief (who you are / tone / how to analyze the topic) with all plot-quote anchors removed; a block of 8 overriding rules sits at the end of every prompt — topic-first, every turn must add new progress, no verbatim or paraphrased repetition, 1–3 sentences, no character-backstory roleplay. The host pulls digressions back and interrupts repeated points. `ConsensusTracker` extracts 2–4 concrete agreements and 1–3 disagreements per pass.

**AI gateway resilience** (`AiClient`):

1. **Global throttle** — an `AtomicLong` enforces a configurable minimum gap (`ai.min-interval-ms`; 100ms in the shipped config, 800ms code fallback) between any two outbound AI requests process-wide, preventing burst 429s during fast debates
2. **429 exponential backoff** — rate-limit responses retry up to 3 times (2s → 4s → 8s) instead of failing like other 4xx errors
3. **Circuit breaker** — 5 consecutive failures open the circuit for 30s with fast-fail, then a half-open probe
4. **Selective retry** — only 5xx / network timeouts retry; 400/401/402 fail fast

**Frontend** (`roundtable.html`): manual controlled SSE reconnect (up to 4 attempts with backoff, "网络抖动，正在回到同一场讨论") instead of native EventSource retries; a buffered sentence-aware typewriter with TextFx animations; interject input pinned under the stage; observer → participant reattachment for the owner; double-click stage for fullscreen.

### 7. Realtime Chatroom

A human-to-human live chat over SSE (no AI) — `RealtimeChatController`, base path `/realtime-chat`.

**Endpoints:**

| Method & Path | Role |
|---|---|
| GET `stream?token=xxx` | SSE subscription. Token travels in the query string (`EventSource` cannot set headers); unauthenticated returns 401 JSON. Emits `chat`, `presence`, and `typing` events; a `: ping` comment frame every 25s keeps proxies from dropping the connection |
| POST `send` | Send a message (`{content}`, max 500 chars). Stored in a bounded in-memory ring (100 messages, restart-cleared) and broadcast to every connected client |
| GET `history` | Last 50 messages (old → new) |
| POST `typing` | Broadcast a "X is typing…" hint (debounced client-side, not persisted) |

**Design notes:**

- **In-memory only** — history is kept in a `CopyOnWriteArrayList` capped at 100 entries; there is no DB persistence, so a restart wipes the transcript (acceptable for a casual mountain chat)
- **Presence** — on connect each client immediately receives the current online count; joins/leaves rebroadcast it via a `presence` event
- **Heartbeat & cleanup** — each emitter gets its own scheduled 25s heartbeat; `onCompletion/onTimeout/onError` all route through `removeClient`, which cancels the heartbeat and rebroadcasts presence after a 100ms coalescing delay
- **30-min SSE timeout** — browsers auto-reconnect on `EventSource` error; the token is re-validated on each reconnect

**Frontend** (`messages.js`): the live chat panel is mounted in `celeste-farewell-remembered-demo.html` (**铭记·山间聊天室**, the header Chat entry) as a single chat view; `messages.html` remains reachable with the original two-pane layout — left rail toggles between **山间聊天** (chat) and **notify** (likes/comments feed); self/other bubbles, an online-count badge, a typing indicator, and a pixel-sticker emoji picker pulled from `Atlases/Portraits/`.

---

## 📚 Technical Deep-Dive

### Backend Service Layer

| Service | Key Responsibilities |
|---------|---------------------|
| `DiaryServiceImpl` | Diary CRUD, blog publishing, AI companion, summaries, snapshots, postcards, proactive bubbles |
| `ChatServiceImpl` | Main AI chat handler, JSON response parsing, emotion validation |
| `MemoryServiceImpl` | RAG: memory extraction, embedding, semantic search, context chunks |
| `LoginServiceImpl` | Auth: BCrypt verify, JWT issue, Redis token store, register |
| `ThreadService` | Async view-count updates (CAS retry), proactive message scheduling |
| `ArticleService` | Blog article CRUD, hot/new/archive lists, view counts |
| `CategoryService` / `TagService` | Taxonomy management |
| `RoundtableEngine` / `RoundtableSession` | Multi-agent debate loop, idempotent session lifecycle, chunked SSE fan-out with reconnect grace |
| `ConsensusTracker` / `TurnScheduler` | Roundtable agreement extraction & next-speaker scheduling |

### Frontend Architecture

```
blog-ui/
├── index.html          → Blog feed (category filter, search, popular, tags)
├── diary.html          → Postcard viewer + Madeline chat (~3300-line diary.js)
├── berryos.html        → BerryOS retro desktop + diary-driven PPT player
├── internet_cafe.html  → Neon-sign scene with layered interior reveal
├── payphone.html       → Snow-night payphone: Madeline sings
├── messages.html       → Legacy two-pane chat + notify page (reuses messages.js)
├── celeste-farewell-remembered-demo.html → Current Chat entry: 铭记·山间聊天室 (reuses messages.js)
├── cassette.html       → BerryOS cassette.exe ambience mixer
├── api-key-setup-enhanced.html → Per-user AI API key setup & test
├── roundtable.html     → Character roundtable: SSE debate, idempotent reconnect, buffered typewriter
├── write.html          → Markdown editor + AI toolbar (Polish, Generate, Madeline)
├── shelf.html          → Dream world (Heart Door, mirror room, Badeline)
├── shop.html           → Oshiro Inn (dialogue, strawberry shop)
├── me.html             → Profile, stats, collection, settings
├── article.html        → Blog article detail (content, comments, likes)
├── archives.html       → Chronological archive
└── login/register.html → Auth pages (JWT token → localStorage)
```

**Key JS Modules**:
- `api.js` — Centralized fetch wrapper with auth interceptors, strawberry balance
- `diary.js` — Immersive typewriter, tool-calling agent SSE, emotion UI, autosave, feather game integration
- `badeline-voice.js` — Badeline emotion voice: `pre+abcabc` loop, per-emotion rate/volume, `sad_solo` special
- `write-madeline.js` — 8-pose pixel avatar, resource optimizer, spatial audio
- `feather-game.js` — Physics engine, difficulty scaling, event system
- `pptgen.js` — Diary-triggered 「topic 与我」deck builder (AI optional, local fallback)

---

## 🧪 Testing & Quality

### Current State
- Unit tests: **22 test classes / 154 cases** — auth chain (`JWTUtils`, `LoginServiceImpl`, `LoginIntercepter`, `TokenServiceImpl`), prod config validation (`ConfigValidator`), TraceId filter, roundtable engine (session CAS/concurrency, consensus, roster, turn scheduling, session bus, history), Badeline stage rules, diary persona checker, faceEmotion mapping, comment/article/memory/RAG services, `ArchitectureTest`; all green (`RoundtableEngineE2eTest` requires the external AI service and is excluded in CI)
- Integration tests: None yet (Testcontainers planned)
- Coverage gate: Not yet configured (JaCoCo planned)
- Static analysis: **Checkstyle + SpotBugs** (zero-baseline, enforced via `mvn verify`)
- CI: **GitHub Actions** (`mvn verify` gate on push/PR) + **Qodana** code quality scan

### Recommended Additions (Testcontainers)

```xml
<!-- Parent pom.xml <dependencyManagement> -->
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>testcontainers-bom</artifactId>
    <version>1.19.0</version>
    <type>pom</type>
    <scope>import</scope>
</dependency>

<!-- blog-api/pom.xml -->
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>junit-jupiter</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>mysql</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>redis</artifactId>
    <scope>test</scope>
</dependency>
```

### CI Pipeline (Actual)

`.github/workflows/ci.yml` runs on every push/PR: JDK 17 setup → Maven cache → `mvn clean verify -B` (compile + 154 unit tests + Checkstyle + SpotBugs). A separate `qodana_code_quality.yml` runs Qodana static analysis with a baseline.

---

## <img src="assets/readme/icons/farewell.png"> Deployment Guide

### Docker Compose (Self-Hosted Reference)

> The live deployment uses Cloudflare Pages (frontend) + Render running the root `Dockerfile` (blog-api) + TiDB Cloud / Upstash. This repo does **not** ship a `docker-compose.yml` or per-module Dockerfiles — the template below is a self-hosting starting point; add the missing admin Dockerfile before enabling the `blog-admin` service.

```yaml
# docker-compose.yml
version: '3.8'
services:
  mysql:
    image: mysql:8.0
    environment:
      MYSQL_DATABASE: blog
      MYSQL_ROOT_PASSWORD: ${MYSQL_PASSWORD}
    volumes: [ mysql_data:/var/lib/mysql ]
    healthcheck:
      test: ["CMD", "mysqladmin", "ping", "-h", "localhost"]
      interval: 10s
      timeout: 5s
      retries: 5

  redis:
    image: redis:7-alpine
    command: redis-server --requirepass ${REDIS_PASSWORD}
    volumes: [ redis_data:/data ]
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 10s

  blog-api:
    build: .  # root Dockerfile builds blog-api
    ports: ["8888:8888"]
    environment:
      SPRING_PROFILES_ACTIVE: prod
      MYSQL_HOST: mysql
      REDIS_HOST: redis
      JWT_SECRET: ${JWT_SECRET}
      R2_ENABLED: ${R2_ENABLED:-false}
      R2_ENDPOINT: ${R2_ENDPOINT}
      R2_BUCKET: ${R2_BUCKET}
      R2_ACCESS_KEY_ID: ${R2_ACCESS_KEY_ID}
      R2_SECRET_ACCESS_KEY: ${R2_SECRET_ACCESS_KEY}
      AI_API_KEY: ${AI_API_KEY}
    depends_on:
      mysql: { condition: service_healthy }
      redis: { condition: service_healthy }
    restart: unless-stopped

  blog-admin:
    build: ./blog-admin  # requires a Dockerfile you provide (not included)
    ports: ["8889:8889"]
    environment:
      SPRING_PROFILES_ACTIVE: prod
      MYSQL_HOST: mysql
    depends_on:
      mysql: { condition: service_healthy }
    restart: unless-stopped

  nginx:
    image: nginx:alpine
    ports: ["80:80", "443:443"]
    volumes:
      - ./nginx.conf:/etc/nginx/nginx.conf:ro
      - ./blog-ui:/usr/share/nginx/html:ro
    depends_on: [blog-api, blog-admin]
    restart: unless-stopped

volumes:
  mysql_data:
  redis_data:
```

**Nginx Config** (serves frontend + reverse proxies API):

```nginx
events { worker_connections 1024; }
http {
  upstream api   { server blog-api:8888; }
  upstream admin { server blog-admin:8889; }

  server {
    listen 80;
    server_name your-domain.com;
    return 301 https://$server_name$request_uri;
  }

  server {
    listen 443 ssl http2;
    server_name your-domain.com;
    ssl_certificate     /etc/ssl/certs/cert.pem;
    ssl_certificate_key /etc/ssl/private/key.pem;

    location / {
      root /usr/share/nginx/html;
      try_files $uri $uri/ /index.html;
    }
    location /api/ {
      proxy_pass http://api;
      proxy_set_header Host $host;
      proxy_set_header X-Real-IP $remote_addr;
      proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
      proxy_set_header X-Forwarded-Proto $scheme;
    }
    location /admin/ {
      proxy_pass http://admin;
      proxy_set_header Host $host;
      proxy_set_header X-Real-IP $remote_addr;
    }
    location /actuator/ {
      allow 10.0.0.0/8;
      deny all;
      proxy_pass http://api;
    }
  }
}
```

### Kubernetes (Helm) — Sketch

```yaml
# helm/values.yaml (key configs)
blog-api:
  replicaCount: 3
  resources:
    limits:   { cpu: "1000m", memory: "1Gi" }
    requests: { cpu: "500m",  memory: "512Mi" }
  autoscaling:
    enabled: true
    minReplicas: 3
    maxReplicas: 10
    targetCPUUtilization: 70
  env:
    - name: JWT_SECRET
      valueFrom: { secretKeyRef: { name: blog-secrets, key: jwt-secret } }
    - name: MYSQL_PASSWORD
      valueFrom: { secretKeyRef: { name: blog-secrets, key: mysql-password } }
blog-admin: { replicaCount: 2 }
nginx:      { replicaCount: 2 }   # TLS via cert-manager + Let's Encrypt
```

---

## <img src="assets/readme/icons/credits.png"> Contribution Guide

We welcome contributions! Please read [CONTRIBUTING.md](CONTRIBUTING.md) first.

### Quick Contribution Flow

```bash
git clone https://github.com/your-username/blog.git
cd blog
git checkout -b feature/your-feature-name
# make changes
mvn clean test -pl blog-api,blog-admin
git commit -m "feat(diary): add emotion trend chart to monthly snapshot"
git push origin feature/your-feature-name
# Open PR against main branch
```

### Coding Standards (Iron Laws from AI Handover)

1. **Verify Before Trust** — After any fix, re-read the file to confirm actual state
2. **No Placeholder Comments** — Never write `// ... existing code ...` in real files
3. **Complete Replacement** — When replacing functions, ensure old code is fully removed
4. **JS Modification Standard** — Provide complete code block + precise line numbers
5. **Fonts** — All text: **Renogare + CelesteZH**; only `#gameDialogName` uses Press Start 2P
6. **Asset Paths** — `celeste-sounds/madeline/...` includes `madeline/` layer
7. **GIF/Pixel Art** — No canvas scanning for size; use fixed pixel values
8. **Commit Messages** — Conventional Commits: `type(scope): description`

### Code Quality Gates (CI)

| Check | Tool | Threshold |
|-------|------|-----------|
| Compile | Maven | Zero errors |
| Unit Tests | JUnit 5 | 154 cases pass; coverage gate not enforced (JaCoCo planned) |
| Integration Tests | Testcontainers | Planned (Testcontainers not wired) |
| Static Analysis | SpotBugs + Checkstyle | Zero critical/high |
| Dependency Scan | OWASP Dependency-Check | Not configured yet |
| SonarQube | SonarCloud | Not configured (Qodana scan is used) |

> CI currently enforces compile + unit tests + Checkstyle/SpotBugs (plus the separate Qodana scan). JaCoCo coverage, Testcontainers integration tests, OWASP Dependency-Check and SonarCloud are planned but not wired yet.

---

## <img src="assets/readme/icons/troubleshooting.png"> FAQ & Troubleshooting

### General

| Question | Answer |
|----------|--------|
| **What is this project?** | Immersive AI diary + blog platform with Celeste theme |
| **Do I need coding skills to use?** | No — end-user ready; coding only for dev/customization |
| **Mobile support?** | Responsive, but optimized for desktop/tablet |
| **AI Models?** | Qwen2.5-7B (chat), bge-m3 (embeddings) via SiliconFlow |
| **Data privacy?** | MySQL storage; prod requires encryption, backups, access control |
| **Own AI key?** | Yes — set `AI_API_KEY` server-side, or use the in-app 🔑 setup (`api-key-setup-enhanced.html`) for a per-user key + connection test |

### Common Issues

| Symptom | Diagnosis Steps |
|---------|-----------------|
| Frontend feature not working | 1. Re-read file to confirm changes  2. Clear browser cache  3. Check console errors |
| Backend 404 | 1. Is port 8888 running?  2. Check `spring.servlet.context-path` |
| Compile "cannot find symbol" | 1. Check import path (e.g. `UserThreadLocal` in `utils` pkg) |
| Constructor mismatch | 1. `@AllArgsConstructor` field order = param order |
| Audio 404 | 1. Path missing `madeline/` layer (`celeste-sounds/madeline/...`) |
| Badeline voice silent | 1. First click/keypress unlocks audio  2. Confirm `badeline-sounds/` restored (10 dirs + `sad_solo`) |
| Emotion display broken | 1. AI response must be one of 7 valid values (else falls back to `default`) |
| `diarySaveCount` weird | 1. Check `localStorage` diary count logic |
| Feather game unresponsive | 1. Browser console for JS errors |
| Postcard generation fails | 1. Backend running?  2. Check logs for AI API errors |
| Roundtable replays from start on reconnect | 1. Backend must run the idempotent build (session reuse requires a restart after the fix)  2. Same user + same topic reuses the RUNNING session; a different topic starts a new one |
| AI errors under fast roundtable turns (429) | 1. `ai.min-interval-ms` throttles globally (raise it for stricter upstream limits)  2. 429 retries with exponential backoff are automatic  3. Circuit breaker fast-fails for 30s after 5 consecutive failures |
| Prometheus empty | 1. `management.prometheus.metrics.export.enabled=true`  2. `/actuator/prometheus` accessible? |

> See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) for an exhaustive guide.

---

## 📈 Roadmap

> 这一节用纯文本维护：旧的图片版把文字烧进了 `.webp`，每次改数字都要重出图，
> 结果 README 长期落后于代码。同步核对日期见本节末尾。

### Recently Completed
- [x] Full-link TraceId tracing (filter + MDC + log pattern + response header)
- [x] AI health indicator driven by circuit-breaker state (`/actuator/health`)
- [x] Actuator + Prometheus metrics
- [x] faceEmotion mapping: Plutchik 8-category → diary-page 7-emotion pool
- [x] RAG retrieval depth: vector cache + time decay (τ=30d) + importance fusion + per-source quota rerank
- [x] Vector store dual implementation: MySQL (zero-dep default) + Milvus HNSW, with automatic degrade
- [x] Cross-provider AI fallback chain, per-call budget tiers, embedding LRU, SSE early-start
- [x] Roundtable streaming host, async judge/summary, isolated side-task executor
- [x] SSE replay buffer with turn validation and Redis-backed mirror
- [x] Reproducible offline eval reports (`docs/EVAL_RESULTS.md`)
- [x] OpenAPI contract via springdoc (`/v3/api-docs`, `/swagger-ui.html`, prod disabled)
- [x] Security: log desensitization (no full JWT in logs), prod startup secret validation
- [x] Debug residue cleanup (no `Thread.sleep` debug blocks / `System.out.println` in main sources)
- [x] Unit tests across auth chain, roundtable engine, emotion pipeline (**403 cases**, `mvn clean verify`)
- [x] Blog features: comments, tags, categories

### Near Term (v1.1)
- [ ] Monthly snapshot lazy-fill verification + backend restart resilience
- [ ] Address AI handover doc §6 legacy items
- [ ] JaCoCo coverage gate (Service layer priority) — 用例数已达标，覆盖率尚未量化
- [ ] Integration tests with Testcontainers (MySQL + Redis)
- [ ] Production latency table against real upstream (TTFT / total / fallback count)

### Mid Term (v1.2)
- [ ] Performance optimization: query + render for large datasets
- [ ] Enhanced diary→blog workflow (batch publish, scheduling)
- [ ] RSS/Atom feed
- [ ] More AI interaction scenarios (prompt templates, few-shot)

### Long Term (v2.0)
- [ ] Horizontal scaling: externalize SSE session state and make the API stateless
- [ ] Community features: lightweight social for blog readers (preserving diary privacy)
- [ ] Multi-modal AI: image understanding (diary illustrations), voice synthesis
- [ ] Mobile app (React Native / Flutter) with offline-first sync

> 不做：微服务拆分 / K8s / 分库分表。当前是单实例量级，拆开只会得到四份没法独立验证的服务；
> 先把状态和会话外置，等真的有水平扩展需求再谈拆分。
>
> 最后同步：2026-12-03，HEAD `1abadb5`。

---

## 👥 Contributors

- Initial development team
- AI handover document maintainers (2026-08-30)
- **You!** — [Contribute your code](CONTRIBUTING.md)!

---

## 📄 Related Documents

| Document | Purpose |
|----------|---------|
| [blog-ui/AI交接文档.md](blog-ui/AI交接文档.md) | Detailed dev handover (Aug 2026) |
| [docs/PROJECT_CONTEXT.md](docs/PROJECT_CONTEXT.md) | Project map, routes, AI architecture, collaboration rules |
| [docs/EVAL_RESULTS.md](docs/EVAL_RESULTS.md) | Reproducible offline eval numbers and their limits |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Contribution guidelines |
| [TROUBLESHOOTING.md](TROUBLESHOOTING.md) | Exhaustive troubleshooting |
| [LICENSE](LICENSE) | MIT License |

### Dev quick reference

```bash
# Frontend has no build step: after editing js/css, refresh the ?v= fingerprint
python scripts/bump-asset-version.py js/diary.js css/diary.css
python scripts/bump-asset-version.py --check        # verify all pages share one version
python scripts/bump-asset-version.py --dry-run js/diary.js

# Offline eval report (also runs in every `mvn test`)
mvn -pl blog-api -Dtest=EvalSummaryTest -Dsurefire.failIfNoSpecifiedTests=false test
cat blog-api/target/eval-summary.md

# Full quality gate: tests + Checkstyle + SpotBugs
mvn clean verify
```

- API contract (dev/local only, disabled in prod): `/v3/api-docs` and `/swagger-ui.html`.
- Archived demo pages live in `blog-ui/_demos/`; they use `<base href="../">`
  and are not linked from the main site. Keep them for reference, don't deploy them as entries.

---

## ⚠️ Production Readiness Note

> This is an educational/demonstration project. Before production deployment, complete:
> - Security assessment (penetration test, dependency scan)
> - Data protection (encryption at rest/in transit, GDPR/PIPL compliance)
> - Load testing (target: 1000 concurrent users, p99 < 500ms)
> - Disaster recovery (backup/restore RTO < 1h, RPO < 5min)
> - Observability stack deployment (Prometheus + Grafana + Loki + Tempo)

---

## 📄 License & Acknowledgments

**MIT License** — see [LICENSE](LICENSE) for details.

### 🙏 Acknowledgments

- [Celeste](https://celestegame.com/) — Inspiring art, characters, and music by **Extremely OK Games (Maddy Makes Games)**
- [SiliconFlow](https://siliconflow.cn/) — Qwen2.5 & bge-m3 model access
- [MyBatis-Plus](https://baomidou.com/) — Elegant database operations
- [Spring Boot](https://spring.io/projects/spring-boot) — Productivity framework
- All contributors who shaped this project 🍓

---

<div align="center">

**Celeste AI Diary Companion Blog** — *Let every word have warmth, let every day have meaning.*

🏔️ *Onward and upward.* 🏔️

<br>


<a href="https://www.star-history.com/?repos=melinhades%2Fceleste-ai-diary-companion-blog&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=melinhades/blog&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=melinhades/blog&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=melinhades/blog&type=date&legend=top-left" />
 </picture>
</a>

</div>
