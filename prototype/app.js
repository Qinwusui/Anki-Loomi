(function () {
  "use strict";

  const DEFAULT_TOKENS = {
    meta: {
      schemaVersion: "1.0.0",
      appName: "恋屿 / Loomi",
      packageId: "com.anki.loomi",
      preset: "custom",
      activeMode: "light"
    },
    colors: {
      light: {
        primary: "#B63E7A",
        secondary: "#DF9677",
        loveAccent: "#913B49",
        micaBackdropStart: "#CFBFC5",
        micaBackdropEnd: "#E6DBFF",
        acrylicSurface: "#F0F0F0",
        cardSurface: "#F8FBFF",
        textPrimary: "#292E38",
        textSecondary: "#5A6475",
        borderHighlight: "#FFFFFF",
        success: "#057A05",
        warning: "#D83B01",
        danger: "#C50F1F"
      },
      dark: {
        primary: "#EE5899",
        secondary: "#514E56",
        loveAccent: "#C64E68",
        micaBackdropStart: "#1F1221",
        micaBackdropEnd: "#17132B",
        acrylicSurface: "#1F2636",
        cardSurface: "#262E40",
        textPrimary: "#F4F6FA",
        textSecondary: "#A8B3C7",
        borderHighlight: "#FFFFFF",
        success: "#54B054",
        warning: "#FAA06B",
        danger: "#FF6B78"
      }
    },
    glass: {
      blurRadiusDp: 26,
      acrylicTintAlpha: 0.54,
      micaTintAlpha: 0.82,
      borderHighlightAlpha: 0.18,
      noiseOpacity: 0.06,
      shadowAlpha: 0.11,
      legacyFallbackAlphaBoost: 0.22
    },
    shapes: {
      cardCornerDp: 15,
      bubbleCornerDp: 15,
      pillCornerDp: 999,
      sheetCornerDp: 23,
      inputCornerDp: 16
    },
    spacing: {
      densityScale: 0.95,
      pagePaddingDp: 19,
      cardGapDp: 14,
      navBarHeightDp: 61,
      navBarFloatingMarginDp: 14
    },
    typography: {
      fontScale: 1.0,
      displayWeight: 700,
      bodyLineHeightRatio: 1.55
    }
  };

  const PRESETS = {
    "fluent-sky": {
      label: "微软晴空蓝",
      light: { primary: "#0078D4", secondary: "#4F6BED", loveAccent: "#E84D7A", micaBackdropStart: "#E9F2FF", micaBackdropEnd: "#FCEEF5" },
      dark: { primary: "#4CC2FF", secondary: "#8B9EFF", loveAccent: "#FF759F", micaBackdropStart: "#0F1726", micaBackdropEnd: "#1D162B" }
    },
    "sakura-mist": {
      label: "樱花柔雾粉",
      light: { primary: "#D9468F", secondary: "#8B5CF6", loveAccent: "#F43F5E", micaBackdropStart: "#FFF0F6", micaBackdropEnd: "#F3EEFF" },
      dark: { primary: "#FF7EB6", secondary: "#B794F4", loveAccent: "#FF6B8B", micaBackdropStart: "#1F1221", micaBackdropEnd: "#17132B" }
    },
    "aurora-mint": {
      label: "极光薄荷青",
      light: { primary: "#0F9D8A", secondary: "#2563EB", loveAccent: "#EC4899", micaBackdropStart: "#E6FAF6", micaBackdropEnd: "#EEF4FF" },
      dark: { primary: "#3FE0C5", secondary: "#60A5FA", loveAccent: "#FF75A8", micaBackdropStart: "#0B1D1E", micaBackdropEnd: "#111A2E" }
    },
    "amber-tea": {
      label: "琥珀暖茶金",
      light: { primary: "#C96A1B", secondary: "#B45309", loveAccent: "#D9467A", micaBackdropStart: "#FFF5EA", micaBackdropEnd: "#FCEFF3" },
      dark: { primary: "#F6AD55", secondary: "#FBBF24", loveAccent: "#FF85A6", micaBackdropStart: "#1F1811", micaBackdropEnd: "#24151D" }
    }
  };

  const COLOR_LABELS = {
    primary: "主色 Primary",
    secondary: "辅助 Secondary",
    loveAccent: "心动粉 Love",
    micaBackdropStart: "Mica 渐变起点",
    micaBackdropEnd: "Mica 渐变终点",
    acrylicSurface: "毛玻璃底色",
    cardSurface: "卡片内层底色",
    textPrimary: "主文字",
    textSecondary: "次级文字",
    borderHighlight: "高光描边",
    success: "成功 Success",
    warning: "警告 Warning",
    danger: "危险 Danger"
  };

  const state = {
    tokens: deepClone(DEFAULT_TOKENS),
    viewport: "phone",
    androidTier: "modern",
    screen: "chat",
    previousScreen: "home",
    partnerOnline: true,
    chatMoreOpen: false,
    chatSearchOpen: false,
    chatSearchQuery: "",
    callSheetOpen: false,
    callDefaultSpeaker: false,
    callAudioAnswerOnly: false,
    voiceDialog: { open: false, mode: "holding", hover: "none", sec: 0 },
    // 交互态数据
    dailyQuestionAnswered: false,
    wishes: [
      { id: 1, text: "一起去青岛看一次橘子海日落", done: true },
      { id: 2, text: "亲手做一顿双人火锅并拍照打卡", done: false },
      { id: 3, text: "去天文馆看星空穹顶电影", done: false }
    ],
    focusModeActive: true,
    coWatchOpen: true,
    coWatchPlaying: true,
    coWatchNoise: "rain",
    mdExpanded: false,
    messages: [
      { id: 1, sender: "partner", type: "text", text: "刚到图书馆占好位置啦，今天风有点大你记得加外套～", time: "20:41", read: true },
      { id: 2, sender: "me", type: "quote", quote: "今天风有点大你记得加外套", text: "收到！等下九点半忙完给你打视频 💛", time: "20:43", read: true },
      { id: 3, sender: "partner", type: "voice", duration: "0:18", time: "20:48", read: true },
      { id: 4, sender: "partner", type: "markdown", time: "20:56", read: true }
    ],
    callMode: "video", // video | audio | focus-blocked
    callMuted: false,
    plazaReactions: { heart: { count: 2, active: true }, cry: { count: 1, active: false }, party: { count: 1, active: false } },
    plazaTree: [
      {
        id: 101, author: "林晚", text: "这张晚霞真的绝美！下次见面我也要拍同款 🌅", depth: 1,
        children: [
          {
            id: 102, author: "陈屿 (我)", text: "必须的，机位我都给你留好了", depth: 2,
            children: [
              {
                id: 103, author: "林晚", text: "拉钩！不许放鸽子哦", depth: 3,
                children: [
                  { id: 104, author: "陈屿 (我)", replyTo: "林晚", text: "拉钩盖章，14天后见！", depth: 4, children: [] }
                ]
              }
            ]
          }
        ]
      }
    ],
    accountSubTab: "devices", // auth | pair | devices
    pairState: "paired", // paired | unpaired | cooling
    privacy: { location: true, fuzzyDistance: false, battery: true, dnd: true, geofence: true, keepAlive: true },
    devices: [
      { id: "dev-1", name: "Xiaomi 15 Ultra (当前设备)", os: "Android 17 · API 37", ip: "114.88.21.* · 上海", active: true },
      { id: "dev-2", name: "Galaxy Tab S10+", os: "Android 16 · 平板", ip: "114.88.21.* · 上海", active: false },
      { id: "dev-3", name: "Chrome Web 管理端", os: "Windows 11", ip: "180.153.* · 上海", active: false }
    ],
    webAdminRole: "admin", // admin | user
    weatherProvider: "open-meteo",
    anniversaries: [
      { title: "恋爱纪念日 · 2周年", date: "2027-07-05", calendar: "公历", daysLeft: 202, remind: "提前7/3/1天" },
      { title: "七夕情人节", date: "农历七月初七", calendar: "农历", daysLeft: 238, remind: "提前7/3/1天" },
      { title: "林晚的生日", date: "2027-03-18", calendar: "公历", daysLeft: 93, remind: "提前7/3/1天" }
    ]
  };

  function deepClone(obj) {
    return JSON.parse(JSON.stringify(obj));
  }

  function hexToRgbTuple(hex) {
    const clean = (hex || "#ffffff").replace("#", "");
    const full = clean.length === 3 ? clean.split("").map((c) => c + c).join("") : clean;
    const num = parseInt(full, 16);
    if (Number.isNaN(num)) return "255, 255, 255";
    return `${(num >> 16) & 255}, ${(num >> 8) & 255}, ${num & 255}`;
  }

  function escapeHtml(str) {
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function showToast(msg) {
    const el = document.getElementById("studioToast");
    el.textContent = msg;
    el.classList.add("show");
    clearTimeout(showToast._t);
    showToast._t = setTimeout(() => el.classList.remove("show"), 2400);
  }

  function applyTokensToCss() {
    const mode = state.tokens.meta.activeMode === "dark" ? "dark" : "light";
    const c = state.tokens.colors[mode];
    const g = state.tokens.glass;
    const s = state.tokens.shapes;
    const sp = state.tokens.spacing;
    const ty = state.tokens.typography;
    const root = document.documentElement.style;

    document.body.setAttribute("data-theme", mode);
    document.body.setAttribute("data-viewport", state.viewport);
    document.body.setAttribute("data-android-tier", state.androidTier);
    document.body.setAttribute("data-screen", state.screen);

    root.setProperty("--tk-primary", c.primary);
    root.setProperty("--tk-secondary", c.secondary);
    root.setProperty("--tk-love", c.loveAccent);
    root.setProperty("--tk-mica-start", c.micaBackdropStart);
    root.setProperty("--tk-mica-end", c.micaBackdropEnd);
    root.setProperty("--tk-acrylic-rgb", hexToRgbTuple(c.acrylicSurface));
    root.setProperty("--tk-card-rgb", hexToRgbTuple(c.cardSurface));
    root.setProperty("--tk-text", c.textPrimary);
    root.setProperty("--tk-text-sec", c.textSecondary);
    root.setProperty("--tk-highlight-rgb", hexToRgbTuple(c.borderHighlight));
    root.setProperty("--tk-success", c.success);
    root.setProperty("--tk-warning", c.warning);
    root.setProperty("--tk-danger", c.danger);

    root.setProperty("--tk-blur", `${g.blurRadiusDp}px`);
    root.setProperty("--tk-acrylic-alpha", String(g.acrylicTintAlpha));
    root.setProperty("--tk-mica-alpha", String(g.micaTintAlpha));
    root.setProperty("--tk-border-alpha", String(g.borderHighlightAlpha));
    root.setProperty("--tk-noise-opacity", String(g.noiseOpacity));
    root.setProperty("--tk-shadow-alpha", String(g.shadowAlpha));
    root.setProperty("--tk-legacy-boost", String(g.legacyFallbackAlphaBoost));

    root.setProperty("--tk-r-card", `${s.cardCornerDp}px`);
    root.setProperty("--tk-r-bubble", `${s.bubbleCornerDp}px`);
    root.setProperty("--tk-r-pill", `${s.pillCornerDp}px`);
    root.setProperty("--tk-r-sheet", `${s.sheetCornerDp}px`);
    root.setProperty("--tk-r-input", `${s.inputCornerDp}px`);

    root.setProperty("--tk-density", String(sp.densityScale));
    root.setProperty("--tk-pad", `${sp.pagePaddingDp}px`);
    root.setProperty("--tk-gap", `${sp.cardGapDp}px`);
    root.setProperty("--tk-nav-h", `${sp.navBarHeightDp}px`);
    root.setProperty("--tk-nav-m", `${sp.navBarFloatingMarginDp}px`);

    root.setProperty("--tk-font-scale", String(ty.fontScale));
    root.setProperty("--tk-display-weight", String(ty.displayWeight));
    root.setProperty("--tk-line-height", String(ty.bodyLineHeightRatio));

    // 更新顶部状态徽章
    const vpText = state.viewport === "phone" ? "📱 手机预览 · 390×844" : state.viewport === "tablet" ? "📲 平板双栏 · 1024×768" : "🖥️ Web 后台 · 1200×760";
    document.getElementById("stageViewportBadge").textContent = vpText;
    document.getElementById("stageTierBadge").textContent = state.androidTier === "modern"
      ? "✨ Android 12–17 RenderEffect 实时模糊"
      : "🧊 Android 8–11 磨砂降级预览（关闭实时模糊）";
    document.getElementById("stagePresetBadge").textContent = "🎨 单主题色：樱花柔雾粉（跟随系统浅/深色）";
    document.getElementById("editingModeBadge").textContent = mode === "dark" ? "当前编辑：深色模式" : "当前编辑：浅色模式";
    document.getElementById("jsonPreview").textContent = JSON.stringify(state.tokens, null, 2);
  }

  function syncNavSelection() {
    document.querySelectorAll("#screenNavList .screen-item").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.screen === state.screen);
    });
    const tabMap = { home: "home", chat: "chat", plaza: "plaza", finance: "finance", anniversary: "anniversary" };
    const activeTab = tabMap[state.screen] || "";
    document.querySelectorAll("#floatingNav .nav-tab, #tabletRail .rail-btn[data-tab]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.tab === activeTab);
    });
  }

  function switchScreen(screenId) {
    if (screenId === "chat" && state.screen !== "chat") {
      state.previousScreen = state.screen;
    }
    state.chatMoreOpen = false;
    state.callSheetOpen = false;
    state.screen = screenId;
    if (screenId === "webadmin" && state.viewport !== "web") {
      setViewport("web");
    } else if (screenId !== "webadmin" && state.viewport === "web") {
      setViewport("phone");
    }
    applyTokensToCss();
    syncNavSelection();
    renderScreen();
  }

  function setViewport(vp) {
    state.viewport = vp;
    document.querySelectorAll("[data-viewport-btn]").forEach((b) => {
      b.classList.toggle("active", b.dataset.viewportBtn === vp);
    });
    applyTokensToCss();
  }

  /* ==================== 屏幕渲染 ==================== */
  function renderScreen() {
    const vp = document.getElementById("appViewport");
    const s = state.screen;
    if (s === "home") vp.innerHTML = renderHomeScreen();
    else if (s === "chat") vp.innerHTML = renderChatScreen();
    else if (s === "call") vp.innerHTML = renderCallScreen();
    else if (s === "plaza") vp.innerHTML = renderPlazaScreen();
    else if (s === "finance") vp.innerHTML = renderFinanceScreen();
    else if (s === "anniversary") vp.innerHTML = renderAnniversaryScreen();
    else if (s === "account") vp.innerHTML = renderAccountScreen();
    else if (s === "widget") vp.innerHTML = renderWidgetScreen();
    else if (s === "webadmin") vp.innerHTML = renderWebAdminScreen();
    bindScreenEvents();
  }

  function renderHomeScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <div>
            <h1 class="page-title">此刻 · 异地空间站</h1>
            <div class="page-subtitle">上海 ↔ 北京 · 实时连接中</div>
          </div>
          <div class="avatar-circle" data-jump-screen="account" title="账号与设备">陈</div>
        </div>

        <div class="two-col-grid">
          <div class="screen-stack">
            <!-- 伴侣实时状态 Hero Card -->
            <div class="glass-card hero-love-banner" id="partnerHeroCard">
              <div class="row-between">
                <div class="row-wrap">
                  <div class="avatar-circle sm">晚</div>
                  <div>
                    <strong>林晚 · 北京海淀</strong>
                    <div class="muted-text">🌤️ 晴转多云 16°C · 2 分钟前同步</div>
                  </div>
                </div>
                <button type="button" class="btn-fluent love" id="btnMissYou">💓 想你了</button>
              </div>
              <div class="row-wrap" style="margin-top:10px;">
                <span class="pill-badge">📍 相距 1,218 km · 温差 6°C</span>
                <span class="pill-badge success">🔋 电量 78%</span>
                <span class="pill-badge warning">🔕 勿扰已开</span>
                <span class="pill-badge love">🌙 昨晚 23:42 晚安</span>
              </div>
            </div>

            <!-- 相恋天数与见面倒计时 -->
            <div class="mini-grid-2">
              <div class="glass-card">
                <div class="muted-text">我们已经相恋</div>
                <div class="big-metric" style="color:var(--tk-love);">528 <span style="font-size:13px;">天</span></div>
                <div class="muted-text">始于 2025.07.05</div>
              </div>
              <div class="glass-card">
                <div class="muted-text">距离下次见面</div>
                <div class="big-metric" style="color:var(--tk-primary);">14 <span style="font-size:13px;">天</span></div>
                <div class="muted-text">12月29日 · 虹桥接机</div>
              </div>
            </div>

            <!-- 每日一问 -->
            <div class="glass-card">
              <div class="row-between">
                <h2 class="card-heading">💬 每日一问 · Day 184</h2>
                <span class="pill-badge ${state.dailyQuestionAnswered ? "success" : "love"}">${state.dailyQuestionAnswered ? "双方已解锁" : "林晚已回答"}</span>
              </div>
              <p style="margin:4px 0 8px;font-weight:600;">“最近哪一个瞬间让你觉得有我在身边真好？”</p>
              ${state.dailyQuestionAnswered ? `
                <div class="tree-reply-box" style="margin-bottom:6px;"><strong>林晚：</strong>昨晚加班走出地铁下雨，看到你提前给我点好的热姜茶。</div>
                <div class="tree-reply-box"><strong>我：</strong>每次打开桌面小组件看到你的电量满格，就很安心。</div>
              ` : `
                <div class="row-between">
                  <span class="muted-text">🔒 你回答后即可查看林晚的答案</span>
                  <button type="button" class="btn-fluent" id="btnAnswerDaily">模拟我已回答</button>
                </div>
              `}
            </div>
          </div>

          <div class="screen-stack">
            <!-- 足迹地图 -->
            <div class="glass-card">
              <div class="row-between">
                <h2 class="card-heading">🗺️ 共同足迹地图</h2>
                <span class="pill-badge">MapLibre + OSM</span>
              </div>
              <svg viewBox="0 0 320 110" width="100%" style="border-radius:12px;background:rgba(0,120,212,0.08);margin:4px 0;">
                <path d="M 55 32 Q 160 6 258 76" fill="none" stroke="var(--tk-love)" stroke-width="2.5" stroke-dasharray="5 4"/>
                <circle cx="55" cy="32" r="6" fill="var(--tk-primary)"/><text x="66" y="36" font-size="11" fill="var(--tk-text)">北京 (林晚)</text>
                <circle cx="258" cy="76" r="6" fill="var(--tk-love)"/><text x="190" y="96" font-size="11" fill="var(--tk-text)">上海 (我)</text>
                <circle cx="195" cy="40" r="4" fill="var(--tk-secondary)"/><text x="168" y="29" font-size="10" fill="var(--tk-text-sec)">青岛 · 打卡过</text>
              </svg>
              <div class="muted-text">已点亮 7 座城市 · 19 张足迹坐标照片</div>
            </div>

            <!-- 时光胶囊 + 安全守护 -->
            <div class="mini-grid-2">
              <div class="glass-card">
                <div class="card-heading">⏳ 时光胶囊</div>
                <div class="muted-text">2 封封存中 · 2027-07-05 2周年纪念日解锁</div>
              </div>
              <div class="glass-card">
                <div class="card-heading">🛡️ 安全守护</div>
                <div class="muted-text">林晚已安全抵达「学校宿舍」地理围栏 · 20:35</div>
              </div>
            </div>

            <!-- 见面愿望清单 -->
            <div class="glass-card">
              <div class="row-between">
                <h2 class="card-heading">✨ 见面愿望清单</h2>
                <span class="muted-text">点击切换</span>
              </div>
              ${state.wishes.map((w) => `
                <div class="wish-item ${w.done ? "done" : ""}" data-wish-id="${w.id}">
                  <span>${w.done ? "☑️" : "⬜"}</span>
                  <span>${escapeHtml(w.text)}</span>
                </div>
              `).join("")}
            </div>
          </div>
        </div>
      </div>
    `;
  }

  function renderChatScreen() {
    const partnerStatusText = state.focusModeActive
      ? "🔕 专注「准备毕业答辩」· 剩余 28 分钟"
      : "北京海淀 · 🌤️ 16°C · 🔋 78%";
    const filteredMsgs = state.chatSearchOpen && state.chatSearchQuery.trim()
      ? state.messages.filter((m) => (m.text || "").includes(state.chatSearchQuery.trim()))
      : state.messages;

    return `
      <div class="chat-screen-shell">
        <!-- 极简标题栏：返回 + 对方头像/昵称/状态/是否在线 + 通话与更多 -->
        <div class="chat-topbar">
          <div class="chat-topbar-left">
            <button type="button" class="icon-circle-btn" id="btnChatBack" title="返回上一页">←</button>
            <div class="avatar-circle sm">晚</div>
            <div class="chat-partner-meta">
              <div class="chat-partner-name-row">
                <span class="chat-partner-name">林晚</span>
                <span class="online-dot ${state.partnerOnline ? "" : "offline"}" title="${state.partnerOnline ? "在线" : "离线"}"></span>
                <span class="muted-text">${state.partnerOnline ? "在线" : "离线"}</span>
              </div>
              <div class="chat-partner-status">${partnerStatusText}</div>
            </div>
          </div>
          <div class="row-wrap">
            <button type="button" class="icon-circle-btn" id="btnOpenCallSheet" title="音视频通话">📞</button>
            <button type="button" class="icon-circle-btn" id="btnChatMore" title="更多操作">⋮</button>
          </div>
          ${state.chatMoreOpen ? `
            <div class="glass-surface chat-more-menu" id="chatMoreMenu">
              <button type="button" class="chat-menu-item" id="btnMenuSearch">🔍 ${state.chatSearchOpen ? "关闭搜索" : "搜索聊天记录"}</button>
              <button type="button" class="chat-menu-item" id="btnToggleFocus">🔕 ${state.focusModeActive ? "结束模拟专注" : "模拟对方专注"}</button>
              <button type="button" class="chat-menu-item" id="btnToggleCoWatch">🎬 ${state.coWatchOpen ? "收起同屏陪伴" : "开启同屏陪伴"}</button>
              <button type="button" class="chat-menu-item" id="btnToggleOnline">🟢 切换对方在线状态</button>
            </div>
          ` : ""}
        </div>

        ${state.chatSearchOpen ? `
          <input type="text" class="fluent-input" id="chatSearchInput" value="${escapeHtml(state.chatSearchQuery)}" placeholder="搜索聊天记录..." />
        ` : ""}

        ${state.focusModeActive ? `
          <div class="glass-card focus-banner">
            <div class="row-between">
              <div>
                <strong>🔕 对方正在专注「准备毕业答辩」</strong>
                <div class="muted-text">普通消息将静默送达，不打扰对方</div>
              </div>
              <button type="button" class="btn-fluent danger" id="btnTriggerUrgent">⚡ 紧急穿透</button>
            </div>
          </div>
        ` : ""}

        ${state.coWatchOpen ? `
          <div class="glass-card cowatch-bar">
            <div class="row-between">
              <div>
                <strong>🎬 同屏陪伴：《爱乐之城》· 00:42:18</strong>
                <div class="muted-text">双方时间轴已同步 · 误差 &lt; 120ms</div>
              </div>
              <button type="button" class="btn-fluent" id="btnCoWatchPlay">${state.coWatchPlaying ? "⏸ 暂停" : "▶ 同步播放"}</button>
            </div>
            <div class="row-wrap" style="margin-top:8px;">
              <button type="button" class="reaction-chip ${state.coWatchNoise === "rain" ? "active" : ""}" data-noise="rain">🌧️ 雨声白噪音</button>
              <button type="button" class="reaction-chip ${state.coWatchNoise === "fire" ? "active" : ""}" data-noise="fire">🔥 壁炉</button>
              <span class="pill-badge love">🎙️ 小窗语音连麦中</span>
            </div>
          </div>
        ` : ""}

        <!-- 消息流 + 右上方悬浮回底气泡 -->
        <div class="chat-stream-wrap">
          <div class="chat-stream-scroll" id="chatStreamScroll">
            ${filteredMsgs.map((m) => renderChatMessage(m)).join("")}
          </div>
          <button type="button" class="glass-surface scroll-bottom-fab" id="btnScrollBottom" title="回到底部">
            ↓
            <span class="scroll-bottom-badge">2</span>
          </button>
        </div>

        <!-- 输入区（已彻底去掉录音按钮；未获焦时按住输入框直接弹出录音对话框） -->
        <div class="glass-surface composer-box">
          <div class="row-wrap">
            <button type="button" class="reaction-chip" data-md-insert="**加粗** ">B</button>
            <button type="button" class="reaction-chip" data-md-insert="*斜体* ">I</button>
            <button type="button" class="reaction-chip" data-md-insert="> 引用 ">”</button>
            <button type="button" class="reaction-chip" data-md-insert="[📷照片] ">📷 拍照</button>
            <button type="button" class="reaction-chip" data-md-insert="[🎬短视频 0:12] ">🎬 视频</button>
          </div>
          <div class="composer-input-row">
            <input type="text" class="fluent-input composer-input-hint" id="chatInput" placeholder="写给你 · 失焦时长按此框直接录音" />
            <button type="button" class="btn-fluent" id="btnSendChat">发送</button>
          </div>
        </div>

        ${state.callSheetOpen ? renderCallBottomSheet() : ""}
        ${state.voiceDialog.open ? renderVoiceRecordDialog() : ""}
      </div>
    `;
  }

  function renderCallBottomSheet() {
    const blocked = state.focusModeActive;
    return `
      <div class="inframe-overlay" id="callSheetBackdrop">
        <div class="glass-surface inframe-sheet" id="callSheetBox">
          <div class="sheet-grabber"></div>
          <div class="call-sheet-banner">
            <div class="row-wrap">
              <div class="avatar-circle sm">晚</div>
              <div>
                <strong>林晚</strong>
                <div class="muted-text">${state.partnerOnline ? "● 在线 · DTLS-SRTP 加密" : "● 当前离线"}</div>
              </div>
            </div>
            <span class="pill-badge ${blocked ? "warning" : "success"}">${blocked ? "🔕 专注中" : "可通话"}</span>
          </div>

          ${blocked ? `
            <div class="glass-card focus-banner" style="padding:10px 12px;">
              <div class="row-between">
                <div class="muted-text" style="color:var(--tk-text);">对方正在专注「准备毕业答辩」，建议稍后拨打</div>
                <button type="button" class="btn-fluent danger" id="btnCallSheetUrgent">⚡ 紧急呼叫</button>
              </div>
            </div>
          ` : ""}

          <div class="call-sheet-grid">
            <button type="button" class="call-option-card" id="btnStartAudioCall" ${blocked ? "disabled" : ""}>
              <div class="call-option-ico">🎙️</div>
              <strong>语音通话</strong>
              <span class="muted-text">高清降噪 · 支持小窗连麦</span>
            </button>
            <button type="button" class="call-option-card" id="btnStartVideoCall" ${blocked ? "disabled" : ""}>
              <div class="call-option-ico">📹</div>
              <strong>视频通话</strong>
              <span class="muted-text">1080p 面对面 · 前后切换</span>
            </button>
          </div>

          <div class="call-quick-switches">
            <button type="button" class="reaction-chip ${state.callDefaultSpeaker ? "active" : ""}" id="btnToggleDefaultSpeaker">🔊 默认免提</button>
            <button type="button" class="reaction-chip ${state.callAudioAnswerOnly ? "active" : ""}" id="btnToggleAudioOnly">🎧 仅音频接听</button>
          </div>

          <button type="button" class="btn-fluent ghost" id="btnCloseCallSheet" style="width:100%;">取消</button>
        </div>
      </div>
    `;
  }

  function renderVoiceRecordDialog() {
    const v = state.voiceDialog;
    const secText = `00:${String(v.sec).padStart(2, "0")}`;
    const bars = [18, 28, 36, 22, 40, 30, 16, 34, 42, 26, 20, 38, 28, 18];
    return `
      <div class="voice-dialog-overlay" id="voiceDialogOverlay">
        <div class="glass-surface voice-dialog-card" id="voiceDialogCard">
          <span class="pill-badge ${v.hover === "cancel" ? "danger" : v.mode === "locked" ? "primary" : "love"}">
            ${v.mode === "locked" ? "🔒 已锁定免提录音" : v.mode === "preview" ? "🎧 试听语音消息" : v.hover === "cancel" ? "松手取消录制" : v.hover === "lock" ? "松手锁定免提" : "正在录音 · 移至两侧取消或锁定"}
          </span>
          <div class="voice-dialog-timer">${secText}</div>
          <div class="voice-wave-bars">
            ${bars.map((h, i) => `<span class="voice-wave-bar" style="height:${v.mode === "preview" ? h : Math.max(10, (h + ((v.sec * 7 + i * 5) % 18)) % 42)}px;"></span>`).join("")}
          </div>

          ${v.mode === "holding" ? `
            <div class="voice-hotzones">
              <div class="voice-hotzone ${v.hover === "cancel" ? "cancel-active" : ""}" id="voiceCancelZone">
                <div class="voice-zone-circle">✕</div>
                <span>移至此处取消</span>
              </div>
              <div class="voice-mic-pulse">🎙️</div>
              <div class="voice-hotzone ${v.hover === "lock" ? "lock-active" : ""}" id="voiceLockZone">
                <div class="voice-zone-circle">🔒</div>
                <span>移至此处锁定</span>
              </div>
            </div>
            <div class="muted-text">提示：移出此对话框松手也会自动取消</div>
          ` : v.mode === "locked" ? `
            <div class="row-wrap" style="width:100%;justify-content:center;gap:10px;">
              <button type="button" class="btn-fluent ghost" id="btnVoiceDiscard">🗑️ 取消</button>
              <button type="button" class="btn-fluent ghost" id="btnVoiceStopPreview">⏹ 试听</button>
              <button type="button" class="btn-fluent" id="btnVoiceSendNow">↑ 发送</button>
            </div>
          ` : `
            <div class="row-wrap" style="width:100%;justify-content:center;gap:10px;">
              <button type="button" class="btn-fluent ghost" id="btnVoiceDiscard">🗑️ 删除</button>
              <button type="button" class="btn-fluent" id="btnVoiceSendNow">↑ 发送语音 (${secText})</button>
            </div>
          `}
        </div>
      </div>
    `;
  }

  function renderChatMessage(m) {
    if (m.type === "voice") {
      const bars = [8, 14, 19, 12, 21, 15, 10, 18, 13, 9, 17, 11];
      return `
        <div class="msg-row ${m.sender}">
          <div class="msg-bubble">
            <div class="voice-bubble-tg">
              <button type="button" class="voice-play-circle">▶</button>
              <div>
                <div class="voice-bars-row">${bars.map((h) => `<span class="voice-bar-item" style="height:${h}px;"></span>`).join("")}</div>
                <div style="font-size:10.5px;opacity:0.8;margin-top:2px;">${m.duration}</div>
              </div>
            </div>
          </div>
          <div class="msg-meta">${m.time} · ${m.read ? "已读" : "已送达"}</div>
        </div>
      `;
    }
    if (m.type === "markdown") {
      return `
        <div class="msg-row ${m.sender}">
          <div class="msg-bubble md-rendered">
            <h4>✨ 周末见面计划 (Markdown 混排)</h4>
            <blockquote>记得带相机和厚围巾，海边晚上很冷～</blockquote>
            <div>• <code>14:00</code> 虹桥机场集合<br/>• <code>18:30</code> 吃炭烤生蚝</div>
            ${state.mdExpanded ? `<div class="md-photo-mock"><span>📍 外滩观景台</span><span>1080p 原图</span></div>` : ""}
            <button type="button" class="reaction-chip" id="btnToggleMdExpand" style="margin-top:6px;">${state.mdExpanded ? "收起图文 ▲" : "展开图文与照片 ▼"}</button>
          </div>
          <div class="msg-meta">${m.time} · CommonMark+GFM</div>
        </div>
      `;
    }
    return `
      <div class="msg-row ${m.sender}">
        <div class="msg-bubble">
          ${m.quote ? `<div style="font-size:11px;opacity:0.85;border-left:2px solid #fff;padding-left:6px;margin-bottom:4px;">回复：${escapeHtml(m.quote)}</div>` : ""}
          ${escapeHtml(m.text)}
        </div>
        <div class="msg-meta">${m.time} · ${m.read ? "已读" : "已送达"}</div>
      </div>
    `;
  }

  function renderCallScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <h1 class="page-title">1v1 WebRTC 实时通话</h1>
          <div class="row-wrap">
            <button type="button" class="reaction-chip ${state.callMode === "video" ? "active" : ""}" data-call-mode="video">视频通话</button>
            <button type="button" class="reaction-chip ${state.callMode === "audio" ? "active" : ""}" data-call-mode="audio">语音通话</button>
            <button type="button" class="reaction-chip ${state.callMode === "focus-blocked" ? "active" : ""}" data-call-mode="focus-blocked">专注拦截态</button>
          </div>
        </div>

        <div class="webrtc-stage">
          <div class="row-between">
            <span class="pill-badge" style="background:rgba(255,255,255,0.16);color:#fff;">🔒 DTLS-SRTP · TURN 28ms</span>
            ${state.callMode === "video" ? `<div class="webrtc-pip">我 (PiP)</div>` : `<span></span>`}
          </div>

          <div style="text-align:center;">
            <div class="avatar-circle" style="width:76px;height:76px;font-size:26px;margin:0 auto 10px;">晚</div>
            <div style="font-size:20px;font-weight:700;">林晚</div>
            <div style="font-size:12.5px;opacity:0.8;margin-top:4px;">
              ${state.callMode === "focus-blocked"
                ? "🔕 对方专注「准备毕业答辩」中，默认静默不响铃"
                : state.callMode === "audio" ? "🎙️ 高清语音通话中 · 04:19" : "📹 1080p 视频通话中 · 04:19"}
            </div>
            ${state.callMode === "focus-blocked" ? `
              <button type="button" class="btn-fluent danger" id="btnCallUrgent" style="margin-top:14px;">⚡ 二次确认发起紧急呼叫</button>
            ` : ""}
          </div>

          <div class="call-controls">
            <button type="button" class="call-circle-btn" id="btnCallMute">${state.callMuted ? "🔇" : "🎙️"}</button>
            <button type="button" class="call-circle-btn">🔊</button>
            <button type="button" class="call-circle-btn">🔄</button>
            <button type="button" class="call-circle-btn hangup" data-jump-screen="chat">📵</button>
          </div>
        </div>
      </div>
    `;
  }

  function renderPlazaScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <div>
            <h1 class="page-title">甜蜜广场</h1>
            <div class="page-subtitle">纯双人私密动态 · Markdown 图文 + 无限树形表态</div>
          </div>
          <span class="pill-badge love">🔒 仅二人可见</span>
        </div>

        <div class="two-col-grid">
          <div class="glass-card md-rendered">
            <div class="row-between">
              <div class="row-wrap">
                <div class="avatar-circle sm">陈</div>
                <div><strong>陈屿 (我)</strong><div class="muted-text">今天 19:20 · 上海徐汇</div></div>
              </div>
              <span class="pill-badge">Markdown</span>
            </div>
            <h4 style="margin-top:10px;">下班路上的粉色晚霞 🌇</h4>
            <p style="margin:4px 0;">拍完第一反应就是发给你看。今天完成清单：</p>
            <div style="font-size:12.5px;">☑️ 买好 12 月 29 日的接机鲜花<br/>☑️ 整理好两周年相册</div>
            <div class="md-photo-mock"><span>📸 IMG_20261215.jpg</span><span>图文混排</span></div>

            <div class="row-wrap" style="margin-top:10px;">
              <button type="button" class="reaction-chip ${state.plazaReactions.heart.active ? "active" : ""}" data-react="heart">❤️ ${state.plazaReactions.heart.count}</button>
              <button type="button" class="reaction-chip ${state.plazaReactions.cry.active ? "active" : ""}" data-react="cry">🥺 ${state.plazaReactions.cry.count}</button>
              <button type="button" class="reaction-chip ${state.plazaReactions.party.active ? "active" : ""}" data-react="party">🎉 ${state.plazaReactions.party.count}</button>
            </div>
          </div>

          <div class="glass-card">
            <div class="row-between">
              <h2 class="card-heading">🌳 树形表态与回复</h2>
              <span class="muted-text">&gt;3 层固定缩进防挤压</span>
            </div>
            <div>${renderTreeNodes(state.plazaTree)}</div>
            <div class="composer-input-row" style="margin-top:10px;">
              <input type="text" class="fluent-input" id="plazaReplyInput" placeholder="在树形表态下继续回复..." />
              <button type="button" class="btn-fluent" id="btnPlazaReply">回复</button>
            </div>
          </div>
        </div>
      </div>
    `;
  }

  function renderTreeNodes(nodes) {
    return nodes.map((n) => `
      <div class="tree-node ${n.depth >= 4 ? "capped" : ""}">
        <div class="tree-reply-box">
          <strong>${escapeHtml(n.author)}</strong>
          ${n.replyTo ? `<span class="pill-badge" style="margin:0 4px;">回复 @${escapeHtml(n.replyTo)}</span>` : ""}
          <span>：${escapeHtml(n.text)}</span>
        </div>
        ${n.children && n.children.length ? renderTreeNodes(n.children) : ""}
      </div>
    `).join("");
  }

  function renderFinanceScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <div>
            <h1 class="page-title">花销与资产 · 三池账本</h1>
            <div class="page-subtitle">个人资产仅本人可改 · 共同资产双方可记且带审计</div>
          </div>
          <span class="pill-badge">CNY ¥</span>
        </div>

        <div class="mini-grid-2">
          <div class="glass-card">
            <div class="muted-text">我的资产 (可编辑)</div>
            <div class="big-metric" style="font-size:22px;">¥ 42,680</div>
            <div class="muted-text">招行 / 支付宝 / 微信</div>
          </div>
          <div class="glass-card">
            <div class="muted-text">伴侣资产 (只读可见)</div>
            <div class="big-metric" style="font-size:22px;">¥ 38,910</div>
            <div class="muted-text">林晚 · 实时透明</div>
          </div>
        </div>

        <div class="glass-card hero-love-banner">
          <div class="row-between">
            <div>
              <div class="muted-text">共同恋爱基金 (双方共管)</div>
              <div class="big-metric">¥ 16,420.00</div>
            </div>
            <span class="pill-badge success">本月分摊已平衡</span>
          </div>
          <div class="muted-text" style="margin-top:6px;">本月共同支出 ¥3,240 · 我出 ¥1,680 / 林晚出 ¥1,560（差额 ¥60）</div>
        </div>

        <div class="glass-card">
          <h2 class="card-heading">📊 近期收支流水</h2>
          <div class="row-between" style="padding:6px 0;border-bottom:1px solid rgba(127,127,127,0.12);">
            <div><strong>✈️ 虹桥接机鲜花预订</strong><div class="muted-text">共同基金 · 操作人：陈屿 · 📎 凭证</div></div>
            <strong style="color:var(--tk-danger);">- ¥268.00</strong>
          </div>
          <div class="row-between" style="padding:6px 0;">
            <div><strong>🍲 约定见面火锅储备金</strong><div class="muted-text">共同基金 · 操作人：林晚</div></div>
            <strong style="color:var(--tk-success);">+ ¥500.00</strong>
          </div>
        </div>
      </div>
    `;
  }

  function renderAnniversaryScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <div>
            <h1 class="page-title">纪念日</h1>
            <div class="page-subtitle">公历 + 农历自动换算 · 提前 7 / 3 / 1 天及当天提醒</div>
          </div>
          <button type="button" class="btn-fluent" id="btnAddAnniv">+ 新增</button>
        </div>

        <div class="glass-card hero-love-banner">
          <div class="muted-text">恋爱起始时间</div>
          <div class="big-metric">2025年07月05日</div>
          <div class="row-wrap" style="margin-top:8px;">
            <span class="pill-badge love">❤️ 已相恋 528 天</span>
            <span class="pill-badge">🔔 前台保活 + WorkManager + FCM</span>
          </div>
        </div>

        ${state.anniversaries.map((a) => `
          <div class="glass-card row-between">
            <div>
              <strong>${escapeHtml(a.title)}</strong>
              <div class="muted-text">${escapeHtml(a.date)} · ${escapeHtml(a.calendar)} · ${escapeHtml(a.remind)}</div>
            </div>
            <div style="text-align:right;">
              <strong style="font-size:18px;color:var(--tk-primary);">${a.daysLeft}</strong>
              <div class="muted-text">天后</div>
            </div>
          </div>
        `).join("")}
      </div>
    `;
  }

  function renderAccountScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <h1 class="page-title">账号、配对与安全</h1>
          <div class="row-wrap">
            <button type="button" class="reaction-chip ${state.accountSubTab === "auth" ? "active" : ""}" data-acc-tab="auth">登录/注册</button>
            <button type="button" class="reaction-chip ${state.accountSubTab === "pair" ? "active" : ""}" data-acc-tab="pair">配对/解绑</button>
            <button type="button" class="reaction-chip ${state.accountSubTab === "devices" ? "active" : ""}" data-acc-tab="devices">隐私与设备</button>
          </div>
        </div>

        ${state.accountSubTab === "auth" ? `
          <div class="glass-card screen-stack">
            <h2 class="card-heading">🔐 邮箱验证码注册 / 双 Token 登录</h2>
            <input type="email" class="fluent-input" value="chenyu@loomi.love" readonly />
            <div class="composer-input-row">
              <input type="text" class="fluent-input" value="684920" readonly />
              <button type="button" class="btn-fluent ghost">发送验证码</button>
            </div>
            <input type="password" class="fluent-input" value="••••••••••••" readonly />
            <div class="row-between">
              <span class="pill-badge success">JWT 15m + Refresh 30d 旋转</span>
              <button type="button" class="btn-fluent">登录 / 重置密码</button>
            </div>
          </div>
        ` : state.accountSubTab === "pair" ? `
          <div class="glass-card screen-stack">
            <div class="row-between">
              <h2 class="card-heading">💍 严格一对一配对状态</h2>
              <div class="row-wrap">
                <button type="button" class="reaction-chip ${state.pairState === "paired" ? "active" : ""}" data-pair-state="paired">已配对</button>
                <button type="button" class="reaction-chip ${state.pairState === "unpaired" ? "active" : ""}" data-pair-state="unpaired">未配对预览</button>
                <button type="button" class="reaction-chip ${state.pairState === "cooling" ? "active" : ""}" data-pair-state="cooling">24h 冷静期</button>
              </div>
            </div>
            <p class="muted-text" style="margin:0;">
              ${state.pairState === "paired" ? "当前已与「林晚」稳定绑定，邀请码：LOOMI-7052。" :
                state.pairState === "unpaired" ? "单人预览态：可管理个人资产、本地草稿与外观主题，输入伴侣邀请码后开启双人空间。" :
                "⏳ 24小时解绑冷静期倒计时 23:41:08：双方共享数据已进入只读归档模式，冷静期内可随时撤销。"}
            </p>
          </div>
        ` : `
          <div class="glass-card screen-stack">
            <div class="row-between">
              <h2 class="card-heading">🛡️ 实时状态隐私权限</h2>
              <span class="pill-badge success">Room SQLCipher AES-256</span>
            </div>
            ${[
              ["location", "共享实时定位"],
              ["fuzzyDistance", "仅显示模糊距离（隐藏精确位置）"],
              ["battery", "共享手机电量与充电状态"],
              ["dnd", "共享系统勿扰模式状态"],
              ["geofence", "地理围栏到达安全提醒"],
              ["keepAlive", "Android 轻量前台保活（无 GMS 实时收消息）"]
            ].map(([k, label]) => `
              <label class="row-between" style="cursor:pointer;font-size:12.5px;">
                <span>${label}</span>
                <input type="checkbox" data-privacy-key="${k}" ${state.privacy[k] ? "checked" : ""} />
              </label>
            `).join("")}
          </div>

          <div class="glass-card screen-stack">
            <h2 class="card-heading">📱 已登录设备（支持远程强踢）</h2>
            ${state.devices.map((d) => `
              <div class="row-between" style="padding:6px 0;border-bottom:1px solid rgba(127,127,127,0.12);">
                <div>
                  <strong>${escapeHtml(d.name)}</strong>
                  <div class="muted-text">${escapeHtml(d.os)} · ${escapeHtml(d.ip)}</div>
                </div>
                ${d.active ? `<span class="pill-badge success">本机</span>` : `<button type="button" class="btn-fluent danger" data-kick-dev="${d.id}">踢出</button>`}
              </div>
            `).join("")}
          </div>
        `}
      </div>
    `;
  }

  function renderWidgetScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <h1 class="page-title">桌面小组件 (Jetpack Glance)</h1>
          <span class="pill-badge">Android 8–17</span>
        </div>
        <div class="wallpaper-mock">
          <!-- 4x2 Glance 小组件 -->
          <div class="glass-card">
            <div class="row-between">
              <div class="row-wrap">
                <div class="avatar-circle sm">晚</div>
                <div><strong>林晚 · 北京 16°C 🌤️</strong><div class="muted-text">相距 1,218 km · 🔋78% · 🔕勿扰</div></div>
              </div>
              <button type="button" class="btn-fluent love" id="btnWidgetMiss">💓 想你</button>
            </div>
            <div class="row-between" style="margin-top:10px;">
              <span class="pill-badge love">❤️ 相恋 528 天</span>
              <span class="pill-badge">✈️ 见面还剩 14 天</span>
            </div>
          </div>

          <!-- 2x2 Glance 小组件 -->
          <div class="glass-card" style="width:176px;">
            <div class="muted-text">恋屿 Loomi</div>
            <div class="big-metric" style="font-size:24px;color:var(--tk-love);">528 天</div>
            <div class="muted-text">林晚 16°C · 🔋78%</div>
          </div>
        </div>
      </div>
    `;
  }

  function renderWebAdminScreen() {
    return `
      <div class="screen-stack">
        <div class="page-topbar">
          <div>
            <h1 class="page-title">恋屿 / Loomi · Web 管理与设备控制台</h1>
            <div class="page-subtitle">Go (Gin + pgx/v5 + Redis + coder/websocket) · 单体 embed 托管</div>
          </div>
          <div class="row-wrap">
            <button type="button" class="reaction-chip ${state.webAdminRole === "admin" ? "active" : ""}" data-admin-role="admin">👑 管理员视图</button>
            <button type="button" class="reaction-chip ${state.webAdminRole === "user" ? "active" : ""}" data-admin-role="user">👤 用户自助设备视图</button>
          </div>
        </div>

        <div class="two-col-grid">
          ${state.webAdminRole === "admin" ? `
            <div class="glass-card screen-stack">
              <h2 class="card-heading">📧 SMTP 邮箱与 WebRTC / 地图热配置（AES-256-GCM 密文落库）</h2>
              <div class="mini-grid-2">
                <input type="text" class="fluent-input" value="smtp.exmail.qq.com:465" />
                <input type="text" class="fluent-input" value="noreply@loomi.love" />
                <input type="text" class="fluent-input" value="turn:turn.loomi.love:3478" />
                <select class="fluent-input" id="weatherSelect">
                  <option value="open-meteo" ${state.weatherProvider === "open-meteo" ? "selected" : ""}>Open-Meteo + MapLibre (免 Key)</option>
                  <option value="qweather" ${state.weatherProvider === "qweather" ? "selected" : ""}>和风天气 + 高德地图 (商用 Key)</option>
                </select>
              </div>
              <div class="row-between">
                <span class="pill-badge success">PostgreSQL / Redis / WS Hub 正常</span>
                <button type="button" class="btn-fluent" id="btnSaveAdminCfg">保存并热生效</button>
              </div>
            </div>
          ` : `
            <div class="glass-card">
              <h2 class="card-heading">👤 我的账号与双 Token 会话</h2>
              <p class="muted-text">当前登录账号：chenyu@loomi.love · 可在右侧一键强踢异常设备，WebSocket 将立即断开目标设备并吊销 RefreshToken。</p>
            </div>
          `}

          <div class="glass-card">
            <h2 class="card-heading">💻 活跃设备会话实时监控</h2>
            <table class="admin-table">
              <thead><tr><th>设备</th><th>系统 / 位置</th><th>操作</th></tr></thead>
              <tbody>
                ${state.devices.map((d) => `
                  <tr>
                    <td>${escapeHtml(d.name)}</td>
                    <td>${escapeHtml(d.os)}</td>
                    <td>${d.active ? `<span class="pill-badge success">当前</span>` : `<button type="button" class="btn-fluent danger" data-kick-dev="${d.id}">WS 强踢</button>`}</td>
                  </tr>
                `).join("")}
              </tbody>
            </table>
          </div>
        </div>
      </div>
    `;
  }

  function bindScreenEvents() {
    document.querySelectorAll("[data-jump-screen]").forEach((el) => {
      el.addEventListener("click", () => switchScreen(el.dataset.jumpScreen));
    });

    const btnMiss = document.getElementById("btnMissYou") || document.getElementById("btnWidgetMiss");
    if (btnMiss) {
      btnMiss.addEventListener("click", () => {
        const card = document.getElementById("partnerHeroCard");
        if (card) {
          card.classList.remove("miss-pulse");
          void card.offsetWidth;
          card.classList.add("miss-pulse");
        }
        showToast("💓 已向林晚发送「想你了」特定震动！");
      });
    }

    const btnAns = document.getElementById("btnAnswerDaily");
    if (btnAns) {
      btnAns.addEventListener("click", () => {
        state.dailyQuestionAnswered = true;
        renderScreen();
        showToast("🔓 每日一问已双人解锁！");
      });
    }

    document.querySelectorAll("[data-wish-id]").forEach((el) => {
      el.addEventListener("click", () => {
        const id = Number(el.dataset.wishId);
        const target = state.wishes.find((w) => w.id === id);
        if (target) {
          target.done = !target.done;
          renderScreen();
        }
      });
    });

    const btnBack = document.getElementById("btnChatBack");
    if (btnBack) {
      btnBack.addEventListener("click", () => switchScreen(state.previousScreen || "home"));
    }

    const btnChatMore = document.getElementById("btnChatMore");
    if (btnChatMore) {
      btnChatMore.addEventListener("click", (e) => {
        e.stopPropagation();
        state.chatMoreOpen = !state.chatMoreOpen;
        renderScreen();
      });
    }

    const btnMenuSearch = document.getElementById("btnMenuSearch");
    if (btnMenuSearch) {
      btnMenuSearch.addEventListener("click", () => {
        state.chatSearchOpen = !state.chatSearchOpen;
        state.chatMoreOpen = false;
        renderScreen();
      });
    }

    const chatSearchInput = document.getElementById("chatSearchInput");
    if (chatSearchInput) {
      chatSearchInput.addEventListener("input", () => {
        state.chatSearchQuery = chatSearchInput.value;
        renderScreen();
      });
    }

    const btnToggleOnline = document.getElementById("btnToggleOnline");
    if (btnToggleOnline) {
      btnToggleOnline.addEventListener("click", () => {
        state.partnerOnline = !state.partnerOnline;
        state.chatMoreOpen = false;
        renderScreen();
      });
    }

    const btnOpenCallSheet = document.getElementById("btnOpenCallSheet");
    if (btnOpenCallSheet) {
      btnOpenCallSheet.addEventListener("click", () => {
        state.callSheetOpen = true;
        state.chatMoreOpen = false;
        renderScreen();
      });
    }

    const btnCloseCallSheet = document.getElementById("btnCloseCallSheet");
    const callBackdrop = document.getElementById("callSheetBackdrop");
    if (btnCloseCallSheet) btnCloseCallSheet.addEventListener("click", () => { state.callSheetOpen = false; renderScreen(); });
    if (callBackdrop) callBackdrop.addEventListener("click", (e) => {
      if (e.target === callBackdrop) { state.callSheetOpen = false; renderScreen(); }
    });

    const btnStartAudio = document.getElementById("btnStartAudioCall");
    if (btnStartAudio) btnStartAudio.addEventListener("click", () => {
      state.callMode = "audio";
      state.callSheetOpen = false;
      switchScreen("call");
    });

    const btnStartVideo = document.getElementById("btnStartVideoCall");
    if (btnStartVideo) btnStartVideo.addEventListener("click", () => {
      state.callMode = "video";
      state.callSheetOpen = false;
      switchScreen("call");
    });

    const btnCallSheetUrgent = document.getElementById("btnCallSheetUrgent");
    if (btnCallSheetUrgent) btnCallSheetUrgent.addEventListener("click", () => {
      state.focusModeActive = false;
      renderScreen();
      showToast("⚡ 已解锁紧急呼叫权限");
    });

    const btnSpk = document.getElementById("btnToggleDefaultSpeaker");
    if (btnSpk) btnSpk.addEventListener("click", () => { state.callDefaultSpeaker = !state.callDefaultSpeaker; renderScreen(); });
    const btnAudOnly = document.getElementById("btnToggleAudioOnly");
    if (btnAudOnly) btnAudOnly.addEventListener("click", () => { state.callAudioAnswerOnly = !state.callAudioAnswerOnly; renderScreen(); });

    const btnScrollBottom = document.getElementById("btnScrollBottom");
    if (btnScrollBottom) btnScrollBottom.addEventListener("click", () => {
      const s = document.getElementById("chatStreamScroll");
      if (s) s.scrollTo({ top: s.scrollHeight, behavior: "smooth" });
      showToast("已回到底部并标记已读");
    });

    // 失焦长按输入框弹出录音对话框 + 拖拽锁定/取消手势
    const chatInput = document.getElementById("chatInput");
    if (chatInput) {
      let holdTimer = null;
      let isHoldingVoice = false;

      const startTimer = () => {
        if (state.voiceDialog.sec !== undefined) {
          clearInterval(window.__loomiVoiceTimer);
          window.__loomiVoiceTimer = setInterval(() => {
            if (!state.voiceDialog.open || state.voiceDialog.mode === "preview") return;
            state.voiceDialog.sec += 1;
            const tEl = document.querySelector(".voice-dialog-timer");
            if (tEl) tEl.textContent = `00:${String(state.voiceDialog.sec).padStart(2, "0")}`;
          }, 1000);
        }
      };

      chatInput.addEventListener("pointerdown", (ev) => {
        // 仅当焦点不在输入框时，长按才触发录音
        if (document.activeElement === chatInput) return;
        ev.preventDefault();
        clearTimeout(holdTimer);
        holdTimer = setTimeout(() => {
          isHoldingVoice = true;
          state.voiceDialog = { open: true, mode: "holding", hover: "none", sec: 0 };
          renderScreen();
          startTimer();
        }, 320);
      });

      const onWinMove = (ev) => {
        if (!isHoldingVoice || !state.voiceDialog.open || state.voiceDialog.mode !== "holding") return;
        const card = document.getElementById("voiceDialogCard");
        const cancelEl = document.getElementById("voiceCancelZone");
        const lockEl = document.getElementById("voiceLockZone");
        if (!card) return;
        const cr = card.getBoundingClientRect();
        const outside = ev.clientX < cr.left || ev.clientX > cr.right || ev.clientY < cr.top || ev.clientY > cr.bottom;
        let nextHover = "none";
        if (outside) {
          nextHover = "cancel";
        } else if (cancelEl) {
          const r = cancelEl.getBoundingClientRect();
          if (ev.clientX >= r.left - 12 && ev.clientX <= r.right + 12 && ev.clientY >= r.top - 12 && ev.clientY <= r.bottom + 12) {
            nextHover = "cancel";
          }
        }
        if (nextHover === "none" && lockEl) {
          const r = lockEl.getBoundingClientRect();
          if (ev.clientX >= r.left - 12 && ev.clientX <= r.right + 12 && ev.clientY >= r.top - 12 && ev.clientY <= r.bottom + 12) {
            nextHover = "lock";
          }
        }
        if (nextHover !== state.voiceDialog.hover) {
          state.voiceDialog.hover = nextHover;
          if (cancelEl) cancelEl.classList.toggle("cancel-active", nextHover === "cancel");
          if (lockEl) lockEl.classList.toggle("lock-active", nextHover === "lock");
        }
      };

      const onWinUp = () => {
        clearTimeout(holdTimer);
        if (!isHoldingVoice) return;
        isHoldingVoice = false;
        window.removeEventListener("pointermove", onWinMove);
        window.removeEventListener("pointerup", onWinUp);
        if (!state.voiceDialog.open || state.voiceDialog.mode !== "holding") return;
        const h = state.voiceDialog.hover;
        if (h === "lock") {
          state.voiceDialog.mode = "locked";
          state.voiceDialog.hover = "none";
          renderScreen();
        } else if (h === "cancel") {
          clearInterval(window.__loomiVoiceTimer);
          state.voiceDialog = { open: false, mode: "holding", hover: "none", sec: 0 };
          renderScreen();
          showToast("已取消录音");
        } else {
          clearInterval(window.__loomiVoiceTimer);
          const sec = Math.max(1, state.voiceDialog.sec);
          state.voiceDialog = { open: false, mode: "holding", hover: "none", sec: 0 };
          state.messages.push({ id: Date.now(), sender: "me", type: "voice", duration: `0:${String(sec).padStart(2, "0")}`, time: "21:16", read: false });
          renderScreen();
          showToast("🎙️ 语音消息已发送");
        }
      };

      window.addEventListener("pointermove", onWinMove);
      window.addEventListener("pointerup", onWinUp);
    }

    const btnVoiceDiscard = document.getElementById("btnVoiceDiscard");
    if (btnVoiceDiscard) btnVoiceDiscard.addEventListener("click", () => {
      clearInterval(window.__loomiVoiceTimer);
      state.voiceDialog = { open: false, mode: "holding", hover: "none", sec: 0 };
      renderScreen();
      showToast("已取消语音录制");
    });

    const btnVoiceStopPreview = document.getElementById("btnVoiceStopPreview");
    if (btnVoiceStopPreview) btnVoiceStopPreview.addEventListener("click", () => {
      clearInterval(window.__loomiVoiceTimer);
      state.voiceDialog.mode = "preview";
      renderScreen();
    });

    const btnVoiceSendNow = document.getElementById("btnVoiceSendNow");
    if (btnVoiceSendNow) btnVoiceSendNow.addEventListener("click", () => {
      clearInterval(window.__loomiVoiceTimer);
      const sec = Math.max(1, state.voiceDialog.sec);
      state.voiceDialog = { open: false, mode: "holding", hover: "none", sec: 0 };
      state.messages.push({ id: Date.now(), sender: "me", type: "voice", duration: `0:${String(sec).padStart(2, "0")}`, time: "21:16", read: false });
      renderScreen();
      showToast("🎙️ 语音消息已发送");
    });

    const btnToggleFocus = document.getElementById("btnToggleFocus");
    if (btnToggleFocus) {
      btnToggleFocus.addEventListener("click", () => {
        state.focusModeActive = !state.focusModeActive;
        renderScreen();
      });
    }

    const btnToggleCoWatch = document.getElementById("btnToggleCoWatch");
    if (btnToggleCoWatch) {
      btnToggleCoWatch.addEventListener("click", () => {
        state.coWatchOpen = !state.coWatchOpen;
        renderScreen();
      });
    }

    const btnCoPlay = document.getElementById("btnCoWatchPlay");
    if (btnCoPlay) {
      btnCoPlay.addEventListener("click", () => {
        state.coWatchPlaying = !state.coWatchPlaying;
        renderScreen();
      });
    }

    document.querySelectorAll("[data-noise]").forEach((el) => {
      el.addEventListener("click", () => {
        state.coWatchNoise = el.dataset.noise;
        renderScreen();
      });
    });

    const btnMd = document.getElementById("btnToggleMdExpand");
    if (btnMd) {
      btnMd.addEventListener("click", () => {
        state.mdExpanded = !state.mdExpanded;
        renderScreen();
      });
    }

    document.querySelectorAll("[data-md-insert]").forEach((el) => {
      el.addEventListener("click", () => {
        const input = document.getElementById("chatInput");
        if (input) {
          input.value += el.dataset.mdInsert;
          input.focus();
        }
      });
    });

    const btnSend = document.getElementById("btnSendChat");
    if (btnSend) {
      btnSend.addEventListener("click", () => {
        const input = document.getElementById("chatInput");
        if (input && input.value.trim()) {
          state.messages.push({ id: Date.now(), sender: "me", type: "text", text: input.value.trim(), time: "21:15", read: false });
          renderScreen();
        }
      });
    }

    const btnUrgent = document.getElementById("btnTriggerUrgent") || document.getElementById("btnCallUrgent");
    if (btnUrgent) {
      btnUrgent.addEventListener("click", () => {
        document.getElementById("urgentDialog").showModal();
      });
    }

    document.querySelectorAll("[data-call-mode]").forEach((el) => {
      el.addEventListener("click", () => {
        state.callMode = el.dataset.callMode;
        renderScreen();
      });
    });

    const btnCallMute = document.getElementById("btnCallMute");
    if (btnCallMute) {
      btnCallMute.addEventListener("click", () => {
        state.callMuted = !state.callMuted;
        renderScreen();
      });
    }

    document.querySelectorAll("[data-react]").forEach((el) => {
      el.addEventListener("click", () => {
        const r = state.plazaReactions[el.dataset.react];
        if (r) {
          r.active = !r.active;
          r.count += r.active ? 1 : -1;
          renderScreen();
        }
      });
    });

    const btnPlazaReply = document.getElementById("btnPlazaReply");
    if (btnPlazaReply) {
      btnPlazaReply.addEventListener("click", () => {
        const inp = document.getElementById("plazaReplyInput");
        if (inp && inp.value.trim()) {
          state.plazaTree.push({ id: Date.now(), author: "陈屿 (我)", text: inp.value.trim(), depth: 1, children: [] });
          renderScreen();
        }
      });
    }

    const btnAddAnniv = document.getElementById("btnAddAnniv");
    if (btnAddAnniv) {
      btnAddAnniv.addEventListener("click", () => {
        state.anniversaries.push({ title: "第一次一起旅行", date: "2027-05-01", calendar: "公历", daysLeft: 137, remind: "提前7/3/1天" });
        renderScreen();
        showToast("🗓️ 已模拟新增纪念日并排期提醒");
      });
    }

    document.querySelectorAll("[data-acc-tab]").forEach((el) => {
      el.addEventListener("click", () => {
        state.accountSubTab = el.dataset.accTab;
        renderScreen();
      });
    });

    document.querySelectorAll("[data-pair-state]").forEach((el) => {
      el.addEventListener("click", () => {
        state.pairState = el.dataset.pairState;
        renderScreen();
      });
    });

    document.querySelectorAll("[data-privacy-key]").forEach((el) => {
      el.addEventListener("change", () => {
        state.privacy[el.dataset.privacyKey] = el.checked;
        showToast("🛡️ 隐私权限设置已更新");
      });
    });

    document.querySelectorAll("[data-kick-dev]").forEach((el) => {
      el.addEventListener("click", () => {
        state.devices = state.devices.filter((d) => d.id !== el.dataset.kickDev);
        renderScreen();
        showToast("⚡ 已通过 WebSocket 强制踢出该设备并吊销 RefreshToken");
      });
    });

    document.querySelectorAll("[data-admin-role]").forEach((el) => {
      el.addEventListener("click", () => {
        state.webAdminRole = el.dataset.adminRole;
        renderScreen();
      });
    });

    const btnSaveAdmin = document.getElementById("btnSaveAdminCfg");
    if (btnSaveAdmin) {
      btnSaveAdmin.addEventListener("click", () => {
        const sel = document.getElementById("weatherSelect");
        if (sel) state.weatherProvider = sel.value;
        showToast("✅ 后台配置已加密保存并热生效");
      });
    }
  }

  /* ==================== 右侧实时样式调节器 ==================== */
  function buildInspector() {
    const mode = state.tokens.meta.activeMode === "dark" ? "dark" : "light";
    const colors = state.tokens.colors[mode];

    const colorContainer = document.getElementById("colorControls");
    colorContainer.innerHTML = Object.keys(COLOR_LABELS).map((key) => `
      <label class="color-item">
        <span>${COLOR_LABELS[key]}</span>
        <input type="color" data-color-key="${key}" value="${colors[key]}" />
      </label>
    `).join("");

    colorContainer.querySelectorAll("input[type='color']").forEach((inp) => {
      inp.addEventListener("input", () => {
        const m = state.tokens.meta.activeMode === "dark" ? "dark" : "light";
        state.tokens.colors[m][inp.dataset.colorKey] = inp.value.toUpperCase();
        state.tokens.meta.preset = "custom";
        applyTokensToCss();
      });
    });

    renderSliderGroup("glassControls", [
      ["glass", "blurRadiusDp", "高斯模糊半径 (blurRadiusDp)", 0, 40, 1, "dp"],
      ["glass", "acrylicTintAlpha", "亚克力透明度 (acrylicTintAlpha)", 0.25, 0.96, 0.01, ""],
      ["glass", "micaTintAlpha", "Mica 背景透明度 (micaTintAlpha)", 0.4, 0.98, 0.01, ""],
      ["glass", "borderHighlightAlpha", "高光描边透明度 (borderHighlightAlpha)", 0, 0.9, 0.02, ""],
      ["glass", "noiseOpacity", "微噪点纹理 (noiseOpacity)", 0, 0.12, 0.005, ""],
      ["glass", "shadowAlpha", "阴影深度 (shadowAlpha)", 0, 0.35, 0.01, ""],
      ["glass", "legacyFallbackAlphaBoost", "Android 8-11 降级补透明度", 0.05, 0.35, 0.01, ""]
    ]);

    renderSliderGroup("shapeControls", [
      ["shapes", "cardCornerDp", "卡片圆角 (cardCornerDp)", 8, 36, 1, "dp"],
      ["shapes", "bubbleCornerDp", "聊天气泡圆角 (bubbleCornerDp)", 8, 28, 1, "dp"],
      ["shapes", "pillCornerDp", "胶囊圆角 (pillCornerDp)", 12, 999, 1, "dp"],
      ["shapes", "sheetCornerDp", "弹窗/舞台圆角 (sheetCornerDp)", 12, 40, 1, "dp"]
    ]);

    renderSliderGroup("layoutControls", [
      ["spacing", "densityScale", "布局密度 (densityScale)", 0.8, 1.25, 0.05, "x"],
      ["spacing", "pagePaddingDp", "页面内边距 (pagePaddingDp)", 10, 28, 1, "dp"],
      ["spacing", "cardGapDp", "卡片间距 (cardGapDp)", 6, 22, 1, "dp"],
      ["spacing", "navBarHeightDp", "底部导航高度 (navBarHeightDp)", 54, 80, 1, "dp"],
      ["typography", "fontScale", "全局字号缩放 (fontScale)", 0.85, 1.25, 0.02, "x"],
      ["typography", "bodyLineHeightRatio", "正文行高比 (bodyLineHeightRatio)", 1.3, 1.85, 0.05, ""]
    ]);
  }

  function renderSliderGroup(containerId, items) {
    const el = document.getElementById(containerId);
    el.innerHTML = items.map(([group, key, label, min, max, step, unit]) => {
      const val = state.tokens[group][key];
      return `
        <div class="slider-row">
          <div class="slider-head">
            <span>${label}</span>
            <strong id="val_${group}_${key}">${val}${unit}</strong>
          </div>
          <input type="range" min="${min}" max="${max}" step="${step}" value="${val}" data-group="${group}" data-key="${key}" data-unit="${unit}" />
        </div>
      `;
    }).join("");

    el.querySelectorAll("input[type='range']").forEach((rng) => {
      rng.addEventListener("input", () => {
        const { group, key, unit } = rng.dataset;
        const num = Number(rng.value);
        state.tokens[group][key] = num;
        document.getElementById(`val_${group}_${key}`).textContent = `${num}${unit}`;
        applyTokensToCss();
      });
    });
  }

  /* ==================== 顶部工作台全局事件 ==================== */
  function initStudioControls() {
    document.querySelectorAll("[data-viewport-btn]").forEach((btn) => {
      btn.addEventListener("click", () => {
        setViewport(btn.dataset.viewportBtn);
        renderScreen();
      });
    });

    document.querySelectorAll("[data-theme-btn]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.tokens.meta.activeMode = btn.dataset.themeBtn;
        document.querySelectorAll("[data-theme-btn]").forEach((b) => b.classList.toggle("active", b === btn));
        buildInspector();
        applyTokensToCss();
      });
    });

    document.querySelectorAll("[data-tier-btn]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.androidTier = btn.dataset.tierBtn;
        document.querySelectorAll("[data-tier-btn]").forEach((b) => b.classList.toggle("active", b === btn));
        applyTokensToCss();
      });
    });

    document.querySelectorAll("#screenNavList .screen-item").forEach((btn) => {
      btn.addEventListener("click", () => switchScreen(btn.dataset.screen));
    });

    document.querySelectorAll("#floatingNav .nav-tab, #tabletRail .rail-btn[data-tab]").forEach((btn) => {
      btn.addEventListener("click", () => switchScreen(btn.dataset.tab));
    });

    document.querySelectorAll("#tabletRail .rail-btn[data-jump-screen], #tabletRail .rail-avatar").forEach((btn) => {
      btn.addEventListener("click", () => switchScreen(btn.dataset.jumpScreen));
    });

    document.querySelectorAll("[data-preset]").forEach((btn) => {
      btn.addEventListener("click", () => {
        showToast("🎨 已锁定单主题色：樱花柔雾粉");
      });
    });

    // 复制 JSON（兼容 file://）
    document.getElementById("btnCopyJson").addEventListener("click", () => {
      const jsonText = JSON.stringify(state.tokens, null, 2);
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(jsonText).then(
          () => showToast("📋 已复制 design-tokens.json 到剪贴板！请粘贴回对话。"),
          () => fallbackCopy(jsonText)
        );
      } else {
        fallbackCopy(jsonText);
      }
    });

    function fallbackCopy(text) {
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      document.body.appendChild(ta);
      ta.select();
      try {
        document.execCommand("copy");
        showToast("📋 已复制 design-tokens.json 到剪贴板！");
      } catch (_e) {
        showToast("⚠️ 自动复制受限，请展开右下角 JSON 预览手动复制");
      }
      document.body.removeChild(ta);
    }

    // 下载 JSON
    document.getElementById("btnDownloadJson").addEventListener("click", () => {
      const blob = new Blob([JSON.stringify(state.tokens, null, 2)], { type: "application/json" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = "design-tokens.json";
      a.click();
      URL.revokeObjectURL(url);
      showToast("💾 已下载 design-tokens.json");
    });

    // 重置默认
    document.getElementById("btnResetDefaults").addEventListener("click", () => {
      state.tokens = deepClone(DEFAULT_TOKENS);
      document.querySelectorAll("[data-theme-btn]").forEach((b) => b.classList.toggle("active", b.dataset.themeBtn === "light"));
      document.querySelectorAll("[data-preset]").forEach((b) => b.classList.toggle("active", b.dataset.preset === "fluent-sky"));
      buildInspector();
      applyTokensToCss();
      showToast("↺ 已恢复默认 Design Tokens");
    });

    // 导入 JSON Dialog
    const importDlg = document.getElementById("importDialog");
    const importErr = document.getElementById("importError");
    document.getElementById("btnImportJson").addEventListener("click", () => {
      importErr.hidden = true;
      document.getElementById("importTextarea").value = JSON.stringify(state.tokens, null, 2);
      importDlg.showModal();
    });
    document.getElementById("btnCancelImport").addEventListener("click", () => importDlg.close());
    document.getElementById("btnConfirmImport").addEventListener("click", () => {
      try {
        const parsed = JSON.parse(document.getElementById("importTextarea").value);
        if (!parsed.colors?.light || !parsed.colors?.dark || !parsed.glass || !parsed.shapes) {
          throw new Error("缺少必需字段：colors.light / colors.dark / glass / shapes");
        }
        state.tokens = parsed;
        buildInspector();
        applyTokensToCss();
        importDlg.close();
        showToast("📥 已导入并应用样式 JSON！");
      } catch (err) {
        importErr.textContent = `JSON 格式或 Schema 校验失败：${err.message}`;
        importErr.hidden = false;
      }
    });

    // 紧急穿透 Dialog
    const urgentDlg = document.getElementById("urgentDialog");
    document.getElementById("btnCancelUrgent").addEventListener("click", () => urgentDlg.close());
    document.getElementById("btnConfirmUrgent").addEventListener("click", () => {
      urgentDlg.close();
      showToast("⚡ 已发送紧急穿透提醒，对方设备已响铃！");
    });
  }

  // 启动初始化
  initStudioControls();
  buildInspector();
  applyTokensToCss();
  syncNavSelection();
  renderScreen();
})();
