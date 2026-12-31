(() => {
  const CATEGORIES = ["All", "Music", "Gaming", "Tech", "Anime", "News", "Live", "Podcasts"];
  const SB_CATS = ["sponsor", "selfpromo", "intro", "outro", "interaction", "preview"];
  const SB_COLORS = {
    sponsor: "#10b981",
    selfpromo: "#f59e0b",
    intro: "#38bdf8",
    outro: "#60a5fa",
    interaction: "#a855f7",
    preview: "#f472b6",
  };
  const ACCENTS = ["", "#ff4f79", "#60cdff", "#9b8cff", "#34d399", "#f59e0b", "#ff9ec6", "#ef4444"];
  const SPEEDS = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];
  const SLEEP_OPTS = [0, 15, 30, 45, 60, -1]; // -1 = end of video

  const state = {
    view: "home",
    category: "All",
    searchQuery: "",
    feed: [],
    shorts: [],
    shortIndex: -1,
    watch: null,
    resolved: null,
    activeQuality: null,
    triedUrls: new Set(),
    ariaRetried: false,
    playerMode: "idle", // idle | direct | embed
    votes: null,
    segments: [],
    skippedUuids: new Set(),
    theater: false,
    musicMode: false,
    sleepUntil: 0,
    sleepEndOfVideo: false,
    autoplayTimer: null,
    autoplayLeft: 0,
    stallTimer: null,
    ctrlHideTimer: null,
    lastStatFlush: 0,
    unflushedWatchSec: 0,
    lastTimeSec: 0,
    seeking: false,
    audioCtx: null,
    eqNodes: null,
    eqWired: false,
    fx: { bright: 1, contrast: 1, sat: 1, hue: 0, audioOn: false, bass: 0, mid: 0, treble: 0 },
    library: {
      data: {
        history: [],
        saved: [],
        subs: [],
        blacklist: [],
        positions: {},
        stats: { videos_watched: 0, watch_seconds: 0, sb_segments_skipped: 0, sb_seconds_skipped: 0 },
        settings: {
          theme: "obsidian",
          accent: "",
          card_layout: "rounded",
          nav_style: "rail",
          border_glow: true,
          lite_motion: false,
          sponsorblock: true,
          sb_autoskip: true,
          ryd: true,
          autoplay: true,
          data_saver: false,
          music_mode: false,
          playback_speed: 1.0,
          default_quality: 720,
          custom_aria_url: "",
          custom_aria_key: "",
          sb_categories: [...SB_CATS],
        },
      },
      incognito: false,
    },
  };

  const $ = (id) => document.getElementById(id);
  const videoEl = $("videoEl");
  const audioEl = $("audioEl");
  const playerFrame = $("playerFrame");

  function invoke(cmd, args = {}) {
    const tauri = window.__TAURI__;
    if (tauri?.core?.invoke) return tauri.core.invoke(cmd, args);
    return Promise.reject(new Error("Tauri IPC unavailable"));
  }

  let toastTimer = null;
  function toast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2800);
  }

  function compact(n) {
    if (n >= 10_000_000) return `${Math.floor(n / 1_000_000)}M`;
    if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1).replace(/\.0$/, "")}M`;
    if (n >= 10_000) return `${Math.floor(n / 1_000)}K`;
    if (n >= 1_000) return `${(n / 1_000).toFixed(1).replace(/\.0$/, "")}K`;
    return String(n);
  }

  function fmtSec(s) {
    const tot = Math.max(0, Math.floor(Number.isFinite(s) ? s : 0));
    const h = Math.floor(tot / 3600);
    const m = Math.floor((tot % 3600) / 60);
    const r = tot % 60;
    if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(r).padStart(2, "0")}`;
    return `${m}:${String(r).padStart(2, "0")}`;
  }

  function parseDurText(text) {
    if (!text) return 0;
    const parts = String(text).trim().split(":").map((x) => parseInt(x, 10));
    if (parts.some((x) => Number.isNaN(x))) return 0;
    return parts.reduce((acc, v) => acc * 60 + v, 0);
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;");
  }

  function closeModals() {
    ["quickModal", "aboutModal"].forEach((id) => $(id).classList.add("hidden"));
  }

  function closePlayerPopovers() {
    ["qualityPop", "speedPop", "sleepPop"].forEach((id) => $(id).classList.add("hidden"));
  }

  // ---------- Theme & UI Studio ----------
  function applyVisualSettings() {
    const s = state.library.data.settings;
    const root = document.documentElement;
    root.setAttribute("data-theme", s.theme || "obsidian");
    root.setAttribute("data-layout", s.card_layout || "rounded");
    root.setAttribute("data-nav", s.nav_style || "rail");
    root.setAttribute("data-glow", String(s.border_glow !== false));
    root.setAttribute("data-lite", String(Boolean(s.lite_motion)));
    if (s.accent) root.style.setProperty("--accent", s.accent);
    else root.style.removeProperty("--accent");

    document.querySelectorAll(".theme-chip").forEach((b) => {
      b.classList.toggle("active", b.dataset.themePick === (s.theme || "obsidian"));
    });
    document.querySelectorAll("[data-layout-pick]").forEach((b) => {
      b.classList.toggle("active", b.dataset.layoutPick === (s.card_layout || "rounded"));
    });
    document.querySelectorAll("[data-nav-pick]").forEach((b) => {
      b.classList.toggle("active", b.dataset.navPick === (s.nav_style || "rail"));
    });
    document.querySelectorAll(".swatch").forEach((b) => {
      b.classList.toggle("active", b.dataset.accent === (s.accent || ""));
    });
  }

  function syncIncognitoUi() {
    const on = Boolean(state.library.incognito);
    $("incognitoBtn").classList.toggle("incog-on", on);
    $("incognitoLabel").textContent = on ? "Incognito ON" : "Incognito";
    $("incogBanner").classList.toggle("hidden", !on);
    $("qaIncogState").textContent = on ? "ON" : "OFF";
  }

  function syncMiniPlayer() {
    const hasActive = Boolean(state.watch) && state.playerMode === "direct" && !videoEl.src.endsWith("about:blank") && Boolean(videoEl.getAttribute("src"));
    const show = hasActive && state.view !== "watch";
    $("miniPlayer").classList.toggle("hidden", !show);
    document.documentElement.classList.toggle("has-mini", show);
    if (show && state.watch) {
      $("miniThumb").src = `https://i.ytimg.com/vi/${state.watch.video_id}/hqdefault.jpg`;
      $("miniTitle").textContent = state.watch.title || state.watch.video_id;
      $("miniChan").textContent = state.musicMode ? `Music • ${state.watch.channel || ""}` : (state.watch.channel || "");
      $("miniPlayBtn").textContent = videoEl.paused ? "▶" : "⏸";
    }
  }

  function setView(name, activeNav = name) {
    state.view = name;
    document.querySelectorAll(".view").forEach((v) => v.classList.remove("active"));
    $(`${name}View`).classList.add("active");
    document.querySelectorAll(".nav-item").forEach((b) => {
      b.classList.toggle("active", b.dataset.view === activeNav);
    });
    if (name !== "watch" && state.playerMode === "embed") {
      playerFrame.src = "about:blank";
      state.playerMode = "idle";
    }
    syncMiniPlayer();
    $("content").scrollTop = 0;
  }

  // ---------- Home Feed & Cards ----------
  function renderChips() {
    const bar = $("chipsBar");
    bar.innerHTML = "";
    CATEGORIES.forEach((cat) => {
      const btn = document.createElement("button");
      btn.className = "chip" + (state.category === cat && !state.searchQuery ? " active" : "");
      btn.textContent = cat;
      btn.onclick = () => {
        state.category = cat;
        state.searchQuery = "";
        $("searchInput").value = "";
        $("searchClear").classList.add("hidden");
        renderChips();
        loadFeed(cat);
      };
      bar.appendChild(btn);
    });
  }

  function renderHero(item) {
    const hero = $("heroCard");
    if (!item || state.searchQuery) {
      hero.classList.add("hidden");
      return;
    }
    hero.classList.remove("hidden");
    hero.innerHTML = `
      <div class="hero-thumb" id="heroPlayArea">
        <img src="${escapeHtml(item.thumbnail)}" alt="" />
        ${item.duration ? `<span class="duration-badge ${item.is_live ? "live" : ""}">${escapeHtml(item.duration)}</span>` : ""}
      </div>
      <div class="hero-info">
        <div class="hero-kicker">Featured • ${escapeHtml(state.category)}</div>
        <h2 class="hero-title">${escapeHtml(item.title)}</h2>
        <div class="hero-meta">${escapeHtml([item.channel, item.views, item.published].filter(Boolean).join(" • "))}</div>
        <div class="hero-actions">
          <button class="pill-btn active" id="heroWatchBtn">Play now</button>
          <button class="pill-btn" id="heroMusicBtn">Music Mode</button>
          <button class="pill-btn" id="heroSaveBtn">Save</button>
        </div>
      </div>
    `;
    $("heroPlayArea").onclick = () => openWatch(item.video_id, item, { music: false });
    $("heroWatchBtn").onclick = () => openWatch(item.video_id, item, { music: false });
    $("heroMusicBtn").onclick = () => openWatch(item.video_id, item, { music: true });
    $("heroSaveBtn").onclick = () => toggleSave(item);
  }

  function showSkeletons(targetId = "videoGrid", count = 12) {
    $(targetId).innerHTML = Array.from({ length: count }, () => `<div class="skeleton"></div>`).join("");
  }

  function makeVideoCard(item, { compactMode = false } = {}) {
    const card = document.createElement("div");
    card.className = compactMode ? "related-card" : "video-card";
    const meta = [item.channel, item.views, item.published].filter(Boolean).join(" • ");
    const showAvatar = !compactMode && !state.library.data.settings.data_saver && item.channel_avatar;
    const savedPos = state.library.data.positions?.[item.video_id] || 0;
    const totalDur = parseDurText(item.duration);
    const pct = totalDur > 0 && savedPos > 5 ? Math.min(100, Math.round((savedPos / totalDur) * 100)) : 0;

    card.innerHTML = `
      <div class="thumb-wrap">
        <img src="${escapeHtml(item.thumbnail)}" loading="lazy" alt="" />
        ${pct > 0 ? `<div class="resume-strip"><i style="width:${pct}%"></i></div>` : ""}
        ${item.duration ? `<span class="duration-badge ${item.is_live ? "live" : item.duration === "SHORT" ? "short" : ""}">${escapeHtml(item.duration)}</span>` : ""}
        ${compactMode ? "" : `<div class="card-quick">
          <button data-act="music" title="Play in Music Mode">♪</button>
          <button data-act="save" title="Save">Save</button>
          <button data-act="block" title="Block channel">Block</button>
        </div>`}
      </div>
      <div class="${compactMode ? "card-info" : "card-body"}">
        ${showAvatar ? `<img class="avatar-sm" src="${escapeHtml(item.channel_avatar)}" loading="lazy" alt="" />` : ""}
        <div class="card-info">
          <div class="card-title">${escapeHtml(item.title)}</div>
          <div class="card-meta">${escapeHtml(meta)}</div>
        </div>
      </div>
    `;
    card.addEventListener("click", async (e) => {
      const act = e.target?.dataset?.act;
      if (act === "save") { e.stopPropagation(); await toggleSave(item); return; }
      if (act === "music") { e.stopPropagation(); openWatch(item.video_id, item, { music: true }); return; }
      if (act === "block") {
        e.stopPropagation();
        await blockChannel(item.channel_id || "", item.channel || "", item.channel_avatar || null);
        return;
      }
      openWatch(item.video_id, item);
    });
    return card;
  }

  async function loadFeed(category = state.category) {
    setView("feed", "home");
    $("searchHeading").classList.add("hidden");
    $("feedEmpty").classList.add("hidden");
    $("heroCard").classList.add("hidden");
    showSkeletons("videoGrid", 12);
    try {
      const items = await invoke("get_feed", { category });
      state.feed = items || [];
      renderHero(state.feed[0]);
      renderVideoGrid(state.feed.slice(1), "No videos returned. Try another category or refresh.");
    } catch (err) {
      $("videoGrid").innerHTML = "";
      $("feedEmpty").classList.remove("hidden");
      $("feedEmpty").textContent = `Could not load feed: ${err}`;
    }
  }

  async function runSearch(query) {
    const q = query.trim();
    if (!q) return loadFeed(state.category);
    state.searchQuery = q;
    $("searchClear").classList.remove("hidden");
    renderChips();
    setView("feed", "home");
    $("heroCard").classList.add("hidden");
    $("searchHeading").classList.remove("hidden");
    $("searchHeading").textContent = `Results for “${q}”`;
    $("feedEmpty").classList.add("hidden");
    showSkeletons("videoGrid", 12);
    try {
      const items = await invoke("search_videos", { query: q });
      state.feed = items || [];
      renderVideoGrid(state.feed, "No matching videos found.");
    } catch (err) {
      $("videoGrid").innerHTML = "";
      $("feedEmpty").classList.remove("hidden");
      $("feedEmpty").textContent = `Search failed: ${err}`;
    }
  }

  function renderVideoGrid(items, emptyMsg) {
    const grid = $("videoGrid");
    grid.innerHTML = "";
    if (!items || !items.length) {
      $("feedEmpty").classList.remove("hidden");
      $("feedEmpty").textContent = emptyMsg;
      return;
    }
    $("feedEmpty").classList.add("hidden");
    items.forEach((it) => grid.appendChild(makeVideoCard(it)));
  }

  // ---------- Shorts Feed & Immersive Modal ----------
  async function loadShorts(force = false) {
    setView("shorts", "shorts");
    if (state.shorts.length && !force) {
      renderShortsGrid();
      return;
    }
    $("shortsEmpty").classList.add("hidden");
    showSkeletons("shortsGrid", 10);
    try {
      state.shorts = await invoke("get_shorts");
      renderShortsGrid();
    } catch (err) {
      $("shortsGrid").innerHTML = "";
      $("shortsEmpty").classList.remove("hidden");
      $("shortsEmpty").textContent = `Shorts failed: ${err}`;
    }
  }

  function renderShortsGrid() {
    const grid = $("shortsGrid");
    grid.innerHTML = "";
    if (!state.shorts.length) {
      $("shortsEmpty").classList.remove("hidden");
      $("shortsEmpty").textContent = "No Shorts available right now.";
      return;
    }
    state.shorts.forEach((s, idx) => {
      const el = document.createElement("div");
      el.className = "short-card";
      el.innerHTML = `
        <img src="${escapeHtml(s.thumbnail)}" loading="lazy" alt="" />
        <div class="short-card-overlay">
          <div class="short-card-title">${escapeHtml(s.title)}</div>
          <div class="short-card-views">${escapeHtml(s.views || s.channel || "Short")}</div>
        </div>
      `;
      el.onclick = () => openShortAt(idx);
      grid.appendChild(el);
    });
  }

  async function openShortAt(idx) {
    if (!state.shorts.length) return;
    stopPrimaryMedia();
    state.shortIndex = (idx + state.shorts.length) % state.shorts.length;
    const item = state.shorts[state.shortIndex];
    const sv = $("shortVideo");
    const si = $("shortIframe");
    $("shortsModal").classList.remove("hidden");
    $("shortPoster").src = item.thumbnail || `https://i.ytimg.com/vi/${item.video_id}/hqdefault.jpg`;
    $("shortTitle").textContent = item.title;
    $("shortMeta").textContent = [item.channel, item.views].filter(Boolean).join(" • ");
    $("shortSourcePill").textContent = "Resolving…";
    $("shortLoading").classList.remove("hidden");
    sv.pause(); sv.removeAttribute("src"); sv.classList.add("hidden");
    si.src = "about:blank"; si.classList.add("hidden");

    try {
      const res = await invoke("resolve_stream", { videoId: item.video_id, preferAriaFirst: false });
      if (state.shorts[state.shortIndex]?.video_id !== item.video_id) return;
      const pick = res.qualities?.find((q) => q.is_muxed && q.height <= 720) || res.qualities?.find((q) => q.is_muxed) || res.qualities?.[0];
      if (pick) {
        $("shortSourcePill").textContent = `${res.source} • ${pick.label}`;
        sv.src = pick.url;
        sv.classList.remove("hidden");
        sv.play().catch(() => {});
      } else {
        $("shortSourcePill").textContent = "Embed Fallback";
        si.src = `https://www.youtube.com/embed/${encodeURIComponent(item.video_id)}?autoplay=1&rel=0&playsinline=1&loop=1`;
        si.classList.remove("hidden");
      }
    } catch {
      $("shortSourcePill").textContent = "Embed Fallback";
      si.src = `https://www.youtube.com/embed/${encodeURIComponent(item.video_id)}?autoplay=1&rel=0&playsinline=1&loop=1`;
      si.classList.remove("hidden");
    } finally {
      $("shortLoading").classList.add("hidden");
    }
  }

  function closeShortsModal() {
    $("shortsModal").classList.add("hidden");
    const sv = $("shortVideo");
    sv.pause(); sv.removeAttribute("src"); sv.load();
    $("shortIframe").src = "about:blank";
  }

  // ---------- VideoFX & Optional AudioFX ----------
  function applyVideoFx() {
    const { bright, contrast, sat, hue } = state.fx;
    videoEl.style.filter = `brightness(${bright}) contrast(${contrast}) saturate(${sat}) hue-rotate(${hue}deg)`;
  }

  function applyAudioEq() {
    if (!state.fx.audioOn) {
      if (state.eqNodes) {
        state.eqNodes.bass.gain.value = 0;
        state.eqNodes.mid.gain.value = 0;
        state.eqNodes.treble.gain.value = 0;
      }
      return;
    }
    if (!state.eqWired) {
      try {
        const Ctx = window.AudioContext || window.webkitAudioContext;
        if (!Ctx) return;
        const ctx = new Ctx();
        const src = ctx.createMediaElementSource(videoEl);
        const bass = ctx.createBiquadFilter(); bass.type = "lowshelf"; bass.frequency.value = 180;
        const mid = ctx.createBiquadFilter(); mid.type = "peaking"; mid.frequency.value = 1200;
        const treble = ctx.createBiquadFilter(); treble.type = "highshelf"; treble.frequency.value = 4200;
        src.connect(bass).connect(mid).connect(treble).connect(ctx.destination);
        state.audioCtx = ctx;
        state.eqNodes = { bass, mid, treble };
        state.eqWired = true;
      } catch {
        toast("Audio EQ unavailable for this stream");
        $("fxAudioOn").checked = false;
        state.fx.audioOn = false;
        return;
      }
    }
    state.audioCtx?.resume?.().catch(() => {});
    state.eqNodes.bass.gain.value = state.fx.bass;
    state.eqNodes.mid.gain.value = state.fx.mid;
    state.eqNodes.treble.gain.value = state.fx.treble;
  }

  // ---------- Custom Stream Player Engine ----------
  function clearStallTimer() {
    clearTimeout(state.stallTimer);
    state.stallTimer = null;
  }

  function clearReadyListener() {
    if (state.onReadyFn) {
      videoEl.removeEventListener("loadeddata", state.onReadyFn);
      state.onReadyFn = null;
    }
  }

  function cancelAutoplay() {
    clearInterval(state.autoplayTimer);
    state.autoplayTimer = null;
    $("autoplayOverlay").classList.add("hidden");
  }

  function stopPrimaryMedia() {
    clearStallTimer();
    clearReadyListener();
    cancelAutoplay();
    flushProgressAndStats(true);
    videoEl.pause();
    videoEl.removeAttribute("src");
    videoEl.load();
    audioEl.pause();
    audioEl.removeAttribute("src");
    audioEl.load();
    playerFrame.src = "about:blank";
    playerFrame.classList.add("hidden");
    $("playerShell").classList.remove("embed-active");
    state.playerMode = "idle";
    syncMiniPlayer();
  }

  function setMusicMode(on, save = false) {
    state.musicMode = Boolean(on);
    $("musicStage").classList.toggle("hidden", !state.musicMode || state.playerMode !== "direct");
    $("ctrlMusic").classList.toggle("active", state.musicMode);
    $("qaMusicState").textContent = state.musicMode ? "ON" : "OFF";
    if (state.watch) {
      $("musicArt").src = `https://i.ytimg.com/vi/${state.watch.video_id}/hqdefault.jpg`;
      $("musicTitle").textContent = state.watch.title || state.watch.video_id;
      $("musicChannel").textContent = state.watch.channel || "";
    }
    if (save) saveSettings({ music_mode: state.musicMode });
    syncMusicVisualizer();
    syncMiniPlayer();
  }

  function syncMusicVisualizer() {
    const playing = !videoEl.paused && !videoEl.ended;
    $("vinylWrap").classList.toggle("spinning", playing);
    $("eqBars").classList.toggle("playing", playing);
  }

  function syncPlayButton() {
    const playing = !videoEl.paused && !videoEl.ended;
    $("playIcon").innerHTML = playing
      ? `<path d="M6 19h4V5H6v14zm8-14v14h4V5h-4z"/>`
      : `<path d="M8 5v14l11-7z"/>`;
    syncMusicVisualizer();
    syncMiniPlayer();
  }

  function renderSponsorMarkers() {
    const layer = $("seekSbLayer");
    layer.innerHTML = "";
    const dur = videoEl.duration;
    if (!dur || !Number.isFinite(dur) || !state.segments.length) return;
    state.segments.forEach((seg) => {
      const left = Math.max(0, Math.min(100, (seg.start / dur) * 100));
      const width = Math.max(0.6, Math.min(100 - left, ((seg.end - seg.start) / dur) * 100));
      const div = document.createElement("div");
      div.className = "sb-seg";
      div.style.left = `${left}%`;
      div.style.width = `${width}%`;
      div.style.background = SB_COLORS[seg.category] || "#10b981";
      layer.appendChild(div);
    });
  }

  function syncSeekUi() {
    const dur = videoEl.duration || 0;
    const cur = videoEl.currentTime || 0;
    if (!state.seeking && dur > 0) {
      const pct = Math.max(0, Math.min(100, (cur / dur) * 100));
      $("seekFill").style.width = `${pct}%`;
      $("seekThumb").style.left = `${pct}%`;
      $("miniFill").style.width = `${pct}%`;
    }
    if (dur > 0 && videoEl.buffered?.length) {
      const bEnd = videoEl.buffered.end(videoEl.buffered.length - 1);
      $("seekBuffer").style.width = `${Math.min(100, (bEnd / dur) * 100)}%`;
    }
    $("timeLabel").textContent = `${fmtSec(cur)} / ${fmtSec(dur)}`;
  }

  function flushProgressAndStats(force = false) {
    if (!state.watch || state.library.incognito || state.playerMode !== "direct") return;
    const now = Date.now();
    if (!force && now - state.lastStatFlush < 10_000) return;
    state.lastStatFlush = now;
    const cur = videoEl.currentTime || 0;
    if (cur > 0) {
      state.library.data.positions[state.watch.video_id] = cur;
      invoke("save_position", { videoId: state.watch.video_id, seconds: cur }).catch(() => {});
    }
    const delta = Math.floor(state.unflushedWatchSec);
    if (delta >= 2) {
      state.unflushedWatchSec = 0;
      invoke("add_stats", { watchDeltaSec: delta, sbSegments: 0, sbSeconds: 0 })
        .then((snap) => { state.library = snap; })
        .catch(() => {});
    }
  }

  function pickDefaultQuality(qualities) {
    if (!qualities?.length) return null;
    const target = state.library.data.settings.default_quality || 720;
    const muxed = qualities.filter((q) => q.is_muxed && !state.triedUrls.has(q.url));
    const pool = muxed.length ? muxed : qualities.filter((q) => !state.triedUrls.has(q.url));
    if (!pool.length) return null;
    const under = pool.filter((q) => q.height <= target).sort((a, b) => b.height - a.height);
    if (under.length) return under[0];
    return [...pool].sort((a, b) => a.height - b.height)[0];
  }

  function activateDirectQuality(q, startAt = 0, sourceLabel = "") {
    if (!q) return false;
    clearStallTimer();
    cancelAutoplay();
    state.activeQuality = q;
    state.triedUrls.add(q.url);
    state.playerMode = "direct";
    playerFrame.src = "about:blank";
    playerFrame.classList.add("hidden");
    $("playerShell").classList.remove("embed-active");
    $("recoveryBar").classList.add("hidden");
    $("playerLoading").classList.remove("hidden");
    $("playerLoadingText").textContent = `Loading ${q.label}${q.is_muxed ? "" : " HD"}…`;
    $("sourcePill").textContent = `${sourceLabel || state.resolved?.source || "Direct"} • ${q.label}`;
    $("ctrlQuality").textContent = q.label;
    setMusicMode(state.musicMode);

    const speed = state.library.data.settings.playback_speed || 1;
    videoEl.src = q.url;
    videoEl.playbackRate = speed;

    if (q.audio_url) {
      audioEl.src = q.audio_url;
      audioEl.playbackRate = speed;
      audioEl.volume = videoEl.volume;
      audioEl.muted = videoEl.muted;
      videoEl.muted = true; // adaptive video track is silent anyway; avoid double mute bug
    } else {
      audioEl.pause();
      audioEl.removeAttribute("src");
      videoEl.muted = $("ctrlVol").value === "0";
    }

    clearReadyListener();
    const onReady = () => {
      state.onReadyFn = null;
      clearStallTimer();
      $("playerLoading").classList.add("hidden");
      if (startAt > 5 && (!videoEl.duration || startAt < videoEl.duration - 8)) {
        videoEl.currentTime = startAt;
        if (q.audio_url) audioEl.currentTime = startAt;
        toast(`Resumed at ${fmtSec(startAt)}`);
      }
      renderSponsorMarkers();
      videoEl.play().catch(() => {});
      if (q.audio_url) audioEl.play().catch(() => {});
      syncPlayButton();
    };
    state.onReadyFn = onReady;
    videoEl.addEventListener("loadeddata", onReady, { once: true });

    state.stallTimer = setTimeout(() => {
      if (state.playerMode === "direct" && videoEl.readyState < 2) {
        tryFallbackOrEmbed("Stream timed out (12s)");
      }
    }, 12_000);
    return true;
  }

  async function tryFallbackOrEmbed(reason = "Stream failed") {
    clearStallTimer();
    const vid = state.watch?.video_id;
    if (!vid) return;

    // 1. Try another un-tried direct quality from current resolve
    const nextQ = pickDefaultQuality(state.resolved?.qualities || []);
    if (nextQ) {
      toast(`${reason} — trying ${nextQ.label}…`);
      activateDirectQuality(nextQ, videoEl.currentTime || 0);
      return;
    }

    // 2. Retry via LazyAria servers once if we haven't yet
    if (!state.ariaRetried) {
      state.ariaRetried = true;
      $("playerLoading").classList.remove("hidden");
      $("playerLoadingText").textContent = "Trying LazyAria backup servers…";
      try {
        const res = await invoke("resolve_stream", { videoId: vid, preferAriaFirst: true });
        if (state.watch?.video_id !== vid) return;
        if (res.qualities?.length) {
          state.resolved = res;
          const aq = pickDefaultQuality(res.qualities);
          if (aq) {
            activateDirectQuality(aq, videoEl.currentTime || 0, res.source);
            return;
          }
        }
      } catch {}
    }

    // 3. Explicit Embed Fallback + visible recovery toolbar (NEVER silent black screen!)
    activateEmbedFallback(vid, videoEl.currentTime || 0, reason);
  }

  function activateEmbedFallback(videoId, startSec = 0, reason = "") {
    clearStallTimer();
    videoEl.pause();
    videoEl.removeAttribute("src");
    audioEl.pause();
    audioEl.removeAttribute("src");
    state.playerMode = "embed";
    $("musicStage").classList.add("hidden");
    $("playerLoading").classList.add("hidden");
    $("playerShell").classList.add("embed-active");
    playerFrame.classList.remove("hidden");
    const st = startSec > 5 ? `&start=${Math.floor(startSec)}` : "";
    playerFrame.src = `https://www.youtube.com/embed/${encodeURIComponent(videoId)}?autoplay=1&rel=0&playsinline=1${st}`;
    $("sourcePill").textContent = "Embed Fallback";
    $("recoveryText").textContent = reason
      ? `${reason}. Showing YouTube embed fallback — if it stays black on emulators/PocketNT, try LazyAria or Open in Browser.`
      : "Playing via YouTube embed fallback. If black screen appears, try LazyAria or Open in Browser.";
    $("recoveryBar").classList.remove("hidden");
    syncMiniPlayer();
  }

  async function resolveAndPlay(videoId, { preferAriaFirst = false, startAt = 0 } = {}) {
    $("playerLoading").classList.remove("hidden");
    $("playerLoadingText").textContent = preferAriaFirst ? "Contacting LazyAria servers…" : "Resolving direct stream…";
    $("sourcePill").textContent = preferAriaFirst ? "LazyAria…" : "Resolving…";
    $("recoveryBar").classList.add("hidden");
    try {
      const res = await invoke("resolve_stream", { videoId, preferAriaFirst });
      if (state.watch?.video_id !== videoId) return;
      state.resolved = res;
      populateTranscriptLangs(res.captions || []);
      if (res.qualities?.length) {
        const pick = pickDefaultQuality(res.qualities) || res.qualities[0];
        activateDirectQuality(pick, startAt, res.source);
      } else {
        activateEmbedFallback(videoId, startAt, res.note || "No direct stream returned");
      }
    } catch (err) {
      if (state.watch?.video_id !== videoId) return;
      activateEmbedFallback(videoId, startAt, `Resolver error: ${err}`);
    }
  }

  function updateWatchActionStates() {
    const w = state.watch;
    if (!w) return;
    const saved = state.library.data.saved.some((x) => x.video_id === w.video_id);
    $("saveBtn").classList.toggle("active", saved);
    $("saveBtn").textContent = saved ? "Saved" : "Save";

    const subbed = w.channel_id && state.library.data.subs.some((s) => s.channel_id === w.channel_id);
    $("subBtn").classList.toggle("active", Boolean(subbed));
    $("subBtn").textContent = subbed ? "Subscribed" : "Subscribe";

    // Return YT Hidden Likes priority matching Android WatchScreen.kt
    const ytLikes = w.like_count && w.like_count !== "0" ? w.like_count : null;
    const rydLikes = state.votes?.likes > 0 ? compact(state.votes.likes) : null;
    const rydRawLikes = state.votes?.raw_likes > 0 ? compact(state.votes.raw_likes) : null;
    const likeLabel = rydLikes || ytLikes || rydRawLikes;
    $("likeBtn").textContent = likeLabel ? `Like · ${likeLabel}` : "Like";

    const dCount = state.votes?.display_dislikes > 0 ? compact(state.votes.display_dislikes) : null;
    $("dislikeBtn").textContent = dCount ? `Dislike · ${dCount}` : "Dislike";

    const lNum = state.votes?.display_likes || 0;
    const dNum = state.votes?.display_dislikes || 0;
    if (lNum + dNum > 0) {
      const pct = Math.round((lNum / (lNum + dNum)) * 100);
      $("ratioWrap").classList.remove("hidden");
      $("ratioFill").style.width = `${pct}%`;
      $("ratioLabel").textContent = `${pct}% liked (RYD)`;
    } else {
      $("ratioWrap").classList.add("hidden");
    }
  }

  async function openWatch(videoId, seed = null, { music = null } = {}) {
    closeShortsModal();
    closePlayerPopovers();
    stopPrimaryMedia();

    state.triedUrls = new Set();
    state.ariaRetried = false;
    state.votes = null;
    state.segments = [];
    state.skippedUuids = new Set();
    state.resolved = null;
    state.activeQuality = null;
    state.sleepEndOfVideo = false;
    if (music !== null) state.musicMode = music;
    else state.musicMode = Boolean(state.library.data.settings.music_mode);

    state.watch = {
      video_id: videoId,
      title: seed?.title || "Loading…",
      channel: seed?.channel || "—",
      channel_id: seed?.channel_id || null,
      channel_avatar: seed?.channel_avatar || null,
      subscribers: "",
      views: seed?.views || "",
      published: seed?.published || "",
      duration: seed?.duration || "",
      like_count: null,
      description: "",
      related: [],
      comments_token: null,
    };

    setView("watch");
    $("playerPoster").src = seed?.thumbnail || `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`;
    $("watchTitle").textContent = state.watch.title;
    $("watchChannel").textContent = state.watch.channel;
    $("watchSubs").textContent = "";
    $("watchStats").textContent = [state.watch.views, state.watch.published].filter(Boolean).join(" • ");
    $("watchDesc").textContent = "";
    $("commentsList").innerHTML = "";
    $("transcriptCard").classList.add("hidden");
    $("transcriptBody").innerHTML = "";
    $("sbBar").classList.add("hidden");
    $("relatedList").innerHTML = "";
    $("loadCommentsBtn").classList.remove("hidden");
    $("autoplayQuick").checked = Boolean(state.library.data.settings.autoplay);
    $("ctrlSpeed").textContent = `${state.library.data.settings.playback_speed || 1}x`;
    setMusicMode(state.musicMode);
    updateWatchActionStates();

    const resumeAt = !state.library.incognito ? (state.library.data.positions?.[videoId] || 0) : 0;

    // Kick off direct stream resolution + metadata + RYD + SponsorBlock in parallel!
    resolveAndPlay(videoId, { preferAriaFirst: false, startAt: resumeAt });

    if (seed && !state.library.incognito) {
      invoke("record_history", {
        entry: {
          video_id: videoId,
          title: seed.title || videoId,
          channel: seed.channel || "",
          channel_id: seed.channel_id || null,
          thumbnail: seed.thumbnail || `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
          duration: seed.duration || "",
          watched_at: 0,
        },
      }).then((snap) => { state.library = snap; }).catch(() => {});
    }

    const s = state.library.data.settings;
    const watchP = invoke("get_watch", { videoId });
    const rydP = s.ryd ? invoke("get_ryd", { videoId }).catch(() => null) : Promise.resolve(null);
    const sbP = s.sponsorblock ? invoke("get_sponsorblock", { videoId, categories: s.sb_categories }).catch(() => []) : Promise.resolve([]);

    try {
      const info = await watchP;
      if (state.watch?.video_id !== videoId) return;
      state.watch = { ...info, duration: seed?.duration || "" };
      $("watchTitle").textContent = info.title || seed?.title || videoId;
      $("watchChannel").textContent = info.channel || "—";
      $("watchSubs").textContent = info.subscribers || "";
      $("musicTitle").textContent = info.title || videoId;
      $("musicChannel").textContent = info.channel || "";
      if (info.channel_avatar && !s.data_saver) {
        $("watchAvatar").src = info.channel_avatar;
        $("watchAvatar").classList.remove("hidden");
      } else {
        $("watchAvatar").classList.add("hidden");
      }
      $("watchStats").textContent = [info.views, info.published].filter(Boolean).join(" • ");
      $("watchDesc").textContent = info.description || "No description.";
      $("loadCommentsBtn").classList.toggle("hidden", !info.comments_token);
      const rel = $("relatedList");
      rel.innerHTML = "";
      (info.related || []).forEach((r) => rel.appendChild(makeVideoCard(r, { compactMode: true })));
      updateWatchActionStates();

      if (!state.library.incognito && info.title) {
        invoke("record_history", {
          entry: {
            video_id: videoId,
            title: info.title,
            channel: info.channel || "",
            channel_id: info.channel_id || null,
            thumbnail: `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
            duration: seed?.duration || "",
            watched_at: 0,
          },
        }).then((snap) => { state.library = snap; }).catch(() => {});
      }
    } catch (err) {
      toast(`Metadata error: ${err}`);
    }

    const votes = await rydP;
    if (state.watch?.video_id === videoId) { state.votes = votes; updateWatchActionStates(); }

    const segs = await sbP;
    if (state.watch?.video_id === videoId && Array.isArray(segs) && segs.length) {
      state.segments = segs;
      renderSponsorMarkers();
      const sb = $("sbBar");
      sb.innerHTML = "";
      sb.classList.remove("hidden");
      segs.forEach((seg) => {
        const b = document.createElement("button");
        b.className = "sb-pill";
        b.textContent = `Skip ${seg.category} (${fmtSec(seg.start)}–${fmtSec(seg.end)})`;
        b.onclick = () => seekTo(seg.end, `Skipped ${seg.category}`);
        sb.appendChild(b);
      });
    }
  }

  function seekTo(sec, toastMsg = "") {
    if (state.playerMode === "direct") {
      const clamped = Math.max(0, Math.min(videoEl.duration || sec, sec));
      videoEl.currentTime = clamped;
      if (state.activeQuality?.audio_url) audioEl.currentTime = clamped;
      if (toastMsg) toast(toastMsg);
    } else if (state.playerMode === "embed" && state.watch) {
      activateEmbedFallback(state.watch.video_id, sec);
      if (toastMsg) toast(toastMsg);
    }
  }

  function playNextRelated() {
    const next = state.watch?.related?.[0];
    if (next) openWatch(next.video_id, next);
    else toast("No next video in queue");
  }

  // ---------- Transcript ----------
  function populateTranscriptLangs(captions) {
    const sel = $("transcriptLang");
    sel.innerHTML = "";
    captions.forEach((c) => {
      const opt = document.createElement("option");
      opt.value = c.base_url;
      opt.textContent = c.name || c.lang;
      sel.appendChild(opt);
    });
  }

  async function loadTranscript() {
    const url = $("transcriptLang").value;
    if (!url) {
      toast("No captions available for this video");
      return;
    }
    $("transcriptCard").classList.remove("hidden");
    $("transcriptBody").innerHTML = `<div class="muted">Loading transcript…</div>`;
    try {
      const lines = await invoke("get_transcript", { baseUrl: url });
      const box = $("transcriptBody");
      box.innerHTML = "";
      if (!lines.length) { box.innerHTML = `<div class="muted">Transcript is empty.</div>`; return; }
      lines.forEach((l) => {
        const row = document.createElement("div");
        row.className = "tr-line";
        row.innerHTML = `<span class="tr-time">${fmtSec(l.start)}</span><span>${escapeHtml(l.text)}</span>`;
        row.onclick = () => seekTo(l.start);
        box.appendChild(row);
      });
    } catch (err) {
      $("transcriptBody").innerHTML = `<div class="muted">Transcript failed: ${escapeHtml(err)}</div>`;
    }
  }

  // ---------- Comments ----------
  async function loadComments() {
    const tok = state.watch?.comments_token;
    if (!tok) return;
    $("loadCommentsBtn").disabled = true;
    $("loadCommentsBtn").textContent = "Loading…";
    try {
      const list = await invoke("get_comments", { token: tok });
      const box = $("commentsList");
      box.innerHTML = "";
      if (!list.length) box.innerHTML = `<div class="muted">No comments available.</div>`;
      else list.forEach((c) => {
        const el = document.createElement("div");
        el.className = "comment-item";
        el.innerHTML = `
          ${c.avatar && !state.library.data.settings.data_saver ? `<img class="avatar-sm" src="${escapeHtml(c.avatar)}" loading="lazy" alt="" />` : ""}
          <div>
            <div class="comment-author">${escapeHtml(c.author)}<span class="comment-time">${escapeHtml(c.published)}</span></div>
            <div class="comment-text">${escapeHtml(c.text)}</div>
            ${c.likes ? `<div class="comment-likes">👍 ${escapeHtml(c.likes)}</div>` : ""}
          </div>`;
        box.appendChild(el);
      });
      $("loadCommentsBtn").classList.add("hidden");
    } catch (err) {
      toast(`Comments error: ${err}`);
    } finally {
      $("loadCommentsBtn").disabled = false;
      $("loadCommentsBtn").textContent = "Load comments";
    }
  }

  // ---------- Library / Stats / Settings ----------
  async function toggleSave(item) {
    if (state.library.incognito) { toast("Paused in Incognito Mode"); return; }
    state.library = await invoke("toggle_saved", {
      entry: {
        video_id: item.video_id,
        title: item.title || item.video_id,
        channel: item.channel || "",
        channel_id: item.channel_id || null,
        thumbnail: item.thumbnail || `https://i.ytimg.com/vi/${item.video_id}/hqdefault.jpg`,
        duration: item.duration || "",
        watched_at: 0,
      },
    });
    updateWatchActionStates();
    toast(state.library.data.saved.some((x) => x.video_id === item.video_id) ? "Saved to Watch Later" : "Removed from Saved");
  }

  async function blockChannel(channelId, name, avatar) {
    if (!channelId && !name) return;
    state.library = await invoke("block_channel", { channel: { channel_id: channelId, name: name || channelId, avatar } });
    state.feed = state.feed.filter((c) => c.channel_id !== channelId && c.channel !== name);
    if (state.view === "feed") renderVideoGrid(state.feed, "No videos remaining.");
    renderBlacklist();
    toast(`Blocked ${name || channelId}`);
  }

  function renderLibrary(tab) {
    setView("library", tab);
    const body = $("libraryBody");
    body.innerHTML = "";
    $("clearHistoryBtn").classList.toggle("hidden", tab !== "history");
    $("libraryTitle").textContent = { history: "Watch History", saved: "Saved Videos", subs: "Local Subscriptions" }[tab] || "Library";

    if (tab === "subs") {
      const subs = state.library.data.subs;
      if (!subs.length) { body.innerHTML = `<div class="empty-state">No local subscriptions yet. Subscribe on any Watch page!</div>`; return; }
      const grid = document.createElement("div");
      grid.className = "sub-grid";
      subs.forEach((ch) => {
        const el = document.createElement("div");
        el.className = "sub-card";
        el.innerHTML = `
          ${ch.avatar ? `<img class="avatar-lg" src="${escapeHtml(ch.avatar)}" alt="" />` : `<div class="avatar-lg"></div>`}
          <div style="min-width:0;flex:1;">
            <div class="card-title">${escapeHtml(ch.name)}</div>
            <div class="card-meta">Click to browse videos</div>
          </div>
          <button class="pill-btn danger-soft" data-unsub="1">Remove</button>`;
        el.onclick = async (e) => {
          if (e.target?.dataset?.unsub) { state.library = await invoke("toggle_sub", { channel: ch }); renderLibrary("subs"); return; }
          $("searchInput").value = ch.name;
          runSearch(ch.name);
        };
        grid.appendChild(el);
      });
      body.appendChild(grid);
      return;
    }

    const list = tab === "history" ? state.library.data.history : state.library.data.saved;
    if (!list.length) {
      body.innerHTML = `<div class="empty-state">${tab === "history" ? "Your watch history is empty." : "No saved videos yet."}</div>`;
      return;
    }
    const grid = document.createElement("div");
    grid.className = "video-grid";
    list.forEach((h) => grid.appendChild(makeVideoCard({ ...h, views: "", published: "", is_live: false })));
    body.appendChild(grid);
  }

  function renderStats() {
    setView("stats", "stats");
    const st = state.library.data.stats || {};
    const d = state.library.data;
    const minsWatched = Math.floor((st.watch_seconds || 0) / 60);
    const cards = [
      ["Videos Watched", st.videos_watched || 0],
      ["Minutes Watched", minsWatched],
      ["Sponsors Skipped", st.sb_segments_skipped || 0],
      ["Seconds Saved", st.sb_seconds_skipped || 0],
      ["Channels Blocked", (d.blacklist || []).length],
      ["Saved Videos", (d.saved || []).length],
      ["Local Subs", (d.subs || []).length],
      ["Saved Positions", Object.keys(d.positions || {}).length],
    ];
    $("statsGrid").innerHTML = cards
      .map(([lbl, val]) => `<div class="stat-card"><div class="stat-val">${compact(val)}</div><div class="stat-lbl">${lbl}</div></div>`)
      .join("");
  }

  function renderSettings() {
    setView("settings", "settings");
    const s = state.library.data.settings;
    applyVisualSettings();
    $("optGlow").checked = s.border_glow !== false;
    $("optLiteMotion").checked = Boolean(s.lite_motion);
    $("optRyd").checked = Boolean(s.ryd);
    $("optSb").checked = Boolean(s.sponsorblock);
    $("optSbAuto").checked = s.sb_autoskip !== false;
    $("optAutoplay").checked = Boolean(s.autoplay);
    $("optMusic").checked = Boolean(s.music_mode);
    $("optDataSaver").checked = Boolean(s.data_saver);
    $("optQuality").value = String(s.default_quality || 720);
    $("ariaUrlInput").value = s.custom_aria_url || "";
    $("ariaKeyInput").value = s.custom_aria_key || "";

    const sw = $("accentSwatches");
    sw.innerHTML = "";
    ACCENTS.forEach((col) => {
      const b = document.createElement("button");
      b.className = "swatch" + ((s.accent || "") === col ? " active" : "");
      b.dataset.accent = col;
      b.title = col ? col : "Theme default";
      b.style.background = col || "linear-gradient(135deg,#ff4f79,#60cdff)";
      b.onclick = () => saveSettings({ accent: col });
      sw.appendChild(b);
    });

    const catBox = $("sbCatChips");
    catBox.innerHTML = "";
    SB_CATS.forEach((cat) => {
      const active = (s.sb_categories || []).includes(cat);
      const b = document.createElement("button");
      b.className = "chip" + (active ? " active" : "");
      b.textContent = cat;
      b.onclick = () => {
        const cur = new Set(s.sb_categories || []);
        if (cur.has(cat)) cur.delete(cat); else cur.add(cat);
        saveSettings({ sb_categories: [...cur] });
      };
      catBox.appendChild(b);
    });
    renderBlacklist();
  }

  function renderBlacklist() {
    const list = state.library.data.blacklist || [];
    $("blacklistCount").textContent = `${list.length} blocked`;
    const body = $("blacklistBody");
    body.innerHTML = "";
    if (!list.length) { body.innerHTML = `<span class="muted">No channels blocked.</span>`; return; }
    list.forEach((b) => {
      const card = document.createElement("div");
      card.className = "bl-card";
      card.innerHTML = `
        ${b.avatar ? `<img class="avatar-sm" src="${escapeHtml(b.avatar)}" alt="" />` : `<div class="avatar-sm"></div>`}
        <div class="bl-name" title="${escapeHtml(b.name || b.channel_id)}">${escapeHtml(b.name || b.channel_id)}</div>
        <button class="pill-btn danger-soft" data-unblock="1">Unhide</button>
      `;
      card.querySelector("button").onclick = async () => {
        state.library = await invoke("unblock_channel", { idOrName: b.channel_id || b.name });
        renderBlacklist();
        toast(`Unblocked ${b.name || b.channel_id}`);
      };
      body.appendChild(card);
    });
  }

  async function saveSettings(patch) {
    const next = { ...state.library.data.settings, ...patch };
    state.library = await invoke("update_settings", { settings: next });
    applyVisualSettings();
    if (state.view === "settings") renderSettings();
    toast("Saved");
  }

  // ---------- Sleep Timer ----------
  function setSleepTimer(mins) {
    state.sleepEndOfVideo = false;
    if (mins === 0) {
      state.sleepUntil = 0;
      $("sleepPill").classList.add("hidden");
      $("qaSleepState").textContent = "OFF";
      toast("Sleep timer OFF");
    } else if (mins === -1) {
      state.sleepUntil = 0;
      state.sleepEndOfVideo = true;
      $("sleepPill").textContent = "Sleep: End of video";
      $("sleepPill").classList.remove("hidden");
      $("qaSleepState").textContent = "End";
      toast("Will pause at end of video");
    } else {
      state.sleepUntil = Date.now() + mins * 60_000;
      $("sleepPill").textContent = `Sleep: ${mins}m`;
      $("sleepPill").classList.remove("hidden");
      $("qaSleepState").textContent = `${mins}m`;
      toast(`Sleep timer set for ${mins}m`);
    }
  }

  setInterval(() => {
    if (state.sleepUntil > 0) {
      const rem = state.sleepUntil - Date.now();
      if (rem <= 0) {
        state.sleepUntil = 0;
        videoEl.pause();
        audioEl.pause();
        $("sleepPill").classList.add("hidden");
        $("qaSleepState").textContent = "OFF";
        toast("Sleep timer paused playback");
      } else {
        const m = Math.ceil(rem / 60_000);
        $("sleepPill").textContent = `Sleep: ${m}m`;
      }
    }
  }, 5_000);

  // ---------- Fullscreen & Player Controls ----------
  async function toggleFullscreen() {
    const win = window.__TAURI__?.window?.getCurrentWindow?.();
    if (win) {
      const cur = await win.isFullscreen();
      await win.setFullscreen(!cur);
    } else if (!document.fullscreenElement) {
      document.documentElement.requestFullscreen?.();
    } else {
      document.exitFullscreen?.();
    }
  }

  function revealControls() {
    const sh = $("playerShell");
    sh.classList.remove("controls-hidden");
    clearTimeout(state.ctrlHideTimer);
    if (!videoEl.paused && !state.musicMode) {
      state.ctrlHideTimer = setTimeout(() => sh.classList.add("controls-hidden"), 2600);
    }
  }

  function bindMediaEvents() {
    videoEl.addEventListener("play", () => {
      if (state.activeQuality?.audio_url) audioEl.play().catch(() => {});
      syncPlayButton();
      revealControls();
    });
    videoEl.addEventListener("pause", () => {
      if (state.activeQuality?.audio_url) audioEl.pause();
      syncPlayButton();
      $("playerShell").classList.remove("controls-hidden");
      flushProgressAndStats(true);
    });
    videoEl.addEventListener("volumechange", () => {
      if (state.activeQuality?.audio_url) audioEl.volume = videoEl.volume;
    });
    videoEl.addEventListener("ratechange", () => {
      if (state.activeQuality?.audio_url) audioEl.playbackRate = videoEl.playbackRate;
    });
    videoEl.addEventListener("seeking", () => {
      if (state.activeQuality?.audio_url) audioEl.currentTime = videoEl.currentTime;
    });
    videoEl.addEventListener("error", () => {
      if (state.playerMode === "direct") tryFallbackOrEmbed("Video decode/network error");
    });
    videoEl.addEventListener("timeupdate", () => {
      const cur = videoEl.currentTime || 0;
      const dt = cur - state.lastTimeSec;
      state.lastTimeSec = cur;
      if (dt > 0 && dt < 2.5 && !videoEl.paused) state.unflushedWatchSec += dt;

      // Drift sync for adaptive HD stream + separate audio
      if (state.activeQuality?.audio_url && !audioEl.paused && Math.abs(audioEl.currentTime - cur) > 0.35) {
        audioEl.currentTime = cur;
      }

      // SponsorBlock real auto-skip
      if (state.library.data.settings.sb_autoskip && state.segments.length) {
        for (const seg of state.segments) {
          if (state.skippedUuids.has(seg.uuid)) continue;
          if (cur >= seg.start && cur < seg.end - 0.5) {
            state.skippedUuids.add(seg.uuid);
            seekTo(seg.end, `Auto-skipped ${seg.category}`);
            if (!state.library.incognito) {
              invoke("add_stats", { watchDeltaSec: 0, sbSegments: 1, sbSeconds: Math.round(seg.end - seg.start) })
                .then((snap) => { state.library = snap; }).catch(() => {});
            }
            break;
          }
        }
      }

      syncSeekUi();
      flushProgressAndStats(false);
    });
    videoEl.addEventListener("ended", () => {
      flushProgressAndStats(true);
      if (state.sleepEndOfVideo) {
        setSleepTimer(0);
        toast("Sleep timer ended playback");
        return;
      }
      if (state.library.data.settings.autoplay && state.watch?.related?.length) {
        const next = state.watch.related[0];
        $("autoplayTitle").textContent = next.title;
        state.autoplayLeft = 5;
        $("autoplaySec").textContent = "5";
        $("autoplayOverlay").classList.remove("hidden");
        clearInterval(state.autoplayTimer);
        state.autoplayTimer = setInterval(() => {
          state.autoplayLeft--;
          $("autoplaySec").textContent = String(state.autoplayLeft);
          if (state.autoplayLeft <= 0) { cancelAutoplay(); openWatch(next.video_id, next); }
        }, 1000);
      }
    });
  }

  function bindEvents() {
    bindMediaEvents();

    $("brandHome").onclick = () => {
      state.searchQuery = "";
      $("searchInput").value = "";
      $("searchClear").classList.add("hidden");
      renderChips();
      loadFeed(state.category);
    };
    $("searchInput").oninput = () => $("searchClear").classList.toggle("hidden", !$("searchInput").value);
    $("searchClear").onclick = () => { $("searchInput").value = ""; $("searchClear").classList.add("hidden"); $("searchInput").focus(); };
    $("searchForm").onsubmit = (e) => { e.preventDefault(); runSearch($("searchInput").value); };
    $("refreshBtn").onclick = () => {
      if (state.view === "shorts") loadShorts(true);
      else if (state.searchQuery) runSearch(state.searchQuery);
      else loadFeed(state.category);
    };
    $("refreshShortsBtn").onclick = () => loadShorts(true);
    $("incognitoBtn").onclick = async () => {
      const on = await invoke("toggle_incognito");
      state.library.incognito = on;
      syncIncognitoUi();
      toast(on ? "Incognito ON (resets on restart)" : "Incognito OFF");
    };
    $("quickActionsBtn").onclick = () => $("quickModal").classList.remove("hidden");
    $("qaIncognito").onclick = () => { $("incognitoBtn").click(); };
    $("qaMusic").onclick = () => { setMusicMode(!state.musicMode, true); toast(state.musicMode ? "Music Mode ON" : "Music Mode OFF"); };
    $("qaSleep").onclick = () => {
      if (state.sleepEndOfVideo) setSleepTimer(0);
      else if (state.sleepUntil > 0) {
        const minsLeft = Math.ceil((state.sleepUntil - Date.now()) / 60_000);
        if (minsLeft <= 15) setSleepTimer(30);
        else if (minsLeft <= 30) setSleepTimer(60);
        else setSleepTimer(-1);
      } else {
        setSleepTimer(15);
      }
    };
    $("qaStats").onclick = () => { closeModals(); renderStats(); };
    $("qaDownloads").onclick = () => invoke("open_downloads_dir").catch((e) => toast(String(e)));
    $("qaStudio").onclick = () => { closeModals(); renderSettings(); };

    document.querySelectorAll("[data-close]").forEach((b) => {
      b.onclick = () => $(b.dataset.close).classList.add("hidden");
    });
    document.querySelectorAll(".modal-backdrop").forEach((m) => {
      m.addEventListener("click", (e) => { if (e.target === m) { if (m.id === "shortsModal") closeShortsModal(); else m.classList.add("hidden"); } });
    });

    document.querySelectorAll(".nav-item").forEach((b) => {
      b.onclick = () => {
        const v = b.dataset.view;
        if (v === "home") loadFeed(state.category);
        else if (v === "shorts") loadShorts(false);
        else if (v === "stats") renderStats();
        else if (v === "settings") renderSettings();
        else renderLibrary(v);
      };
    });

    // Player controls
    $("playerShell").addEventListener("mousemove", revealControls);
    videoEl.addEventListener("click", () => {
      closePlayerPopovers();
      if (videoEl.paused) videoEl.play().catch(() => {}); else videoEl.pause();
    });
    $("ctrlPlay").onclick = () => { if (videoEl.paused) videoEl.play().catch(() => {}); else videoEl.pause(); };
    $("ctrlBack10").onclick = () => seekTo((videoEl.currentTime || 0) - 10);
    $("ctrlFwd10").onclick = () => seekTo((videoEl.currentTime || 0) + 10);
    $("ctrlNext").onclick = playNextRelated;
    $("ctrlMute").onclick = () => {
      if (state.activeQuality?.audio_url) { audioEl.muted = !audioEl.muted; $("ctrlVol").value = audioEl.muted ? "0" : String(audioEl.volume); }
      else { videoEl.muted = !videoEl.muted; $("ctrlVol").value = videoEl.muted ? "0" : String(videoEl.volume); }
    };
    $("ctrlVol").oninput = (e) => {
      const v = parseFloat(e.target.value);
      videoEl.volume = v;
      audioEl.volume = v;
      if (state.activeQuality?.audio_url) audioEl.muted = v === 0;
      else videoEl.muted = v === 0;
    };

    // Seek bar
    const seekTrack = $("seekTrack");
    const calcSeek = (e) => {
      const r = seekTrack.getBoundingClientRect();
      return Math.max(0, Math.min(1, (e.clientX - r.left) / Math.max(1, r.width)));
    };
    seekTrack.addEventListener("mousemove", (e) => {
      const dur = videoEl.duration || 0;
      if (!dur) return;
      const frac = calcSeek(e);
      $("seekTip").classList.remove("hidden");
      $("seekTip").style.left = `${frac * 100}%`;
      $("seekTip").textContent = fmtSec(frac * dur);
    });
    seekTrack.addEventListener("mouseleave", () => $("seekTip").classList.add("hidden"));
    seekTrack.addEventListener("click", (e) => {
      const dur = videoEl.duration || 0;
      if (dur) seekTo(calcSeek(e) * dur);
    });

    // Popovers
    $("ctrlQuality").onclick = (e) => {
      e.stopPropagation();
      const pop = $("qualityPop");
      const wasHidden = pop.classList.contains("hidden");
      closePlayerPopovers();
      if (!wasHidden) return;
      const list = state.resolved?.qualities || [];
      pop.innerHTML = list.length
        ? list.map((q, i) => `<button class="pop-item ${state.activeQuality?.url === q.url ? "active" : ""}" data-qi="${i}"><span>${q.label}</span><span class="pop-badge">${q.is_muxed ? "Muxed" : "HD+Audio"}</span></button>`).join("")
        : `<div class="muted" style="padding:8px">No alternate qualities</div>`;
      pop.querySelectorAll("[data-qi]").forEach((btn) => {
        btn.onclick = () => {
          const q = list[parseInt(btn.dataset.qi, 10)];
          pop.classList.add("hidden");
          activateDirectQuality(q, videoEl.currentTime || 0);
        };
      });
      pop.classList.remove("hidden");
    };
    $("ctrlSpeed").onclick = (e) => {
      e.stopPropagation();
      const pop = $("speedPop");
      const wasHidden = pop.classList.contains("hidden");
      closePlayerPopovers();
      if (!wasHidden) return;
      const cur = videoEl.playbackRate || 1;
      pop.innerHTML = SPEEDS.map((sp) => `<button class="pop-item ${cur === sp ? "active" : ""}" data-sp="${sp}">${sp}x</button>`).join("");
      pop.querySelectorAll("[data-sp]").forEach((btn) => {
        btn.onclick = () => {
          const sp = parseFloat(btn.dataset.sp);
          videoEl.playbackRate = sp;
          if (state.activeQuality?.audio_url) audioEl.playbackRate = sp;
          $("ctrlSpeed").textContent = `${sp}x`;
          saveSettings({ playback_speed: sp });
          pop.classList.add("hidden");
        };
      });
      pop.classList.remove("hidden");
    };
    $("ctrlSleep").onclick = (e) => {
      e.stopPropagation();
      const pop = $("sleepPop");
      const wasHidden = pop.classList.contains("hidden");
      closePlayerPopovers();
      if (!wasHidden) return;
      pop.innerHTML = SLEEP_OPTS.map((m) => `<button class="pop-item" data-sl="${m}">${m === 0 ? "Off" : m === -1 ? "End of video" : `${m} minutes`}</button>`).join("");
      pop.querySelectorAll("[data-sl]").forEach((btn) => {
        btn.onclick = () => { setSleepTimer(parseInt(btn.dataset.sl, 10)); pop.classList.add("hidden"); };
      });
      pop.classList.remove("hidden");
    };

    $("ctrlMusic").onclick = () => { setMusicMode(!state.musicMode); toast(state.musicMode ? "Music Mode ON" : "Music Mode OFF"); };
    $("ctrlFx").onclick = () => $("fxPanel").classList.toggle("hidden");
    $("ctrlPip").onclick = async () => {
      try {
        if (document.pictureInPictureElement) await document.exitPictureInPicture();
        else if (videoEl.requestPictureInPicture) await videoEl.requestPictureInPicture();
        else toast("PiP unavailable on this WebView");
      } catch { toast("PiP unavailable right now"); }
    };
    $("ctrlTheater").onclick = () => { state.theater = !state.theater; $("watchLayout").classList.toggle("theater", state.theater); };
    $("ctrlFull").onclick = toggleFullscreen;

    $("autoplayNowBtn").onclick = () => { cancelAutoplay(); playNextRelated(); };
    $("autoplayCancelBtn").onclick = cancelAutoplay;
    $("autoplayQuick").onchange = (e) => saveSettings({ autoplay: e.target.checked });

    // Recovery buttons
    $("retryDirectBtn").onclick = () => state.watch && resolveAndPlay(state.watch.video_id, { preferAriaFirst: false, startAt: videoEl.currentTime || 0 });
    $("retryAriaBtn").onclick = () => state.watch && resolveAndPlay(state.watch.video_id, { preferAriaFirst: true, startAt: videoEl.currentTime || 0 });
    $("reloadEmbedBtn").onclick = () => state.watch && activateEmbedFallback(state.watch.video_id, 0);
    $("recoveryBrowserBtn").onclick = () => state.watch && invoke("open_external", { url: `https://www.youtube.com/watch?v=${state.watch.video_id}` });

    // VideoFX & AudioFX
    ["fxBright", "fxContrast", "fxSat", "fxHue"].forEach((id) => {
      $(id).oninput = () => {
        state.fx.bright = parseFloat($("fxBright").value);
        state.fx.contrast = parseFloat($("fxContrast").value);
        state.fx.sat = parseFloat($("fxSat").value);
        state.fx.hue = parseFloat($("fxHue").value);
        applyVideoFx();
      };
    });
    $("fxAudioOn").onchange = (e) => { state.fx.audioOn = e.target.checked; applyAudioEq(); };
    ["fxBass", "fxMid", "fxTreble"].forEach((id) => {
      $(id).oninput = () => {
        state.fx.bass = parseFloat($("fxBass").value);
        state.fx.mid = parseFloat($("fxMid").value);
        state.fx.treble = parseFloat($("fxTreble").value);
        applyAudioEq();
      };
    });
    $("fxResetBtn").onclick = () => {
      state.fx = { bright: 1, contrast: 1, sat: 1, hue: 0, audioOn: false, bass: 0, mid: 0, treble: 0 };
      $("fxBright").value = "1"; $("fxContrast").value = "1"; $("fxSat").value = "1"; $("fxHue").value = "0";
      $("fxAudioOn").checked = false; $("fxBass").value = "0"; $("fxMid").value = "0"; $("fxTreble").value = "0";
      applyVideoFx(); applyAudioEq();
    };

    // Watch Actions
    $("subBtn").onclick = async () => {
      if (!state.watch?.channel_id) { toast("Channel ID unavailable"); return; }
      if (state.library.incognito) { toast("Paused in Incognito Mode"); return; }
      state.library = await invoke("toggle_sub", { channel: { channel_id: state.watch.channel_id, name: state.watch.channel, avatar: state.watch.channel_avatar } });
      updateWatchActionStates();
    };
    $("likeBtn").onclick = () => toast("Sign-in likes disabled on anonymous Win11 build");
    $("dislikeBtn").onclick = () => toast("Powered by Return YouTube Dislike");
    $("saveBtn").onclick = () => state.watch && toggleSave({
      video_id: state.watch.video_id, title: state.watch.title, channel: state.watch.channel,
      channel_id: state.watch.channel_id, thumbnail: `https://i.ytimg.com/vi/${state.watch.video_id}/hqdefault.jpg`, duration: state.watch.duration || "",
    });
    $("downloadBtn").onclick = async () => {
      const q = state.activeQuality || state.resolved?.qualities?.find((x) => x.is_muxed);
      if (!q) { toast("No direct MP4 stream to download (try LazyAria)"); return; }
      toast("Downloading to Downloads\\SparkyTube…");
      try {
        const path = await invoke("download_stream", { url: q.url, filename: `${state.watch?.title || state.watch?.video_id}.mp4` });
        toast(`Saved: ${path}`);
      } catch (err) { toast(`Download failed: ${err}`); }
    };
    $("transcriptBtn").onclick = loadTranscript;
    $("transcriptLang").onchange = loadTranscript;
    $("transcriptCloseBtn").onclick = () => $("transcriptCard").classList.add("hidden");
    $("aboutBtn").onclick = () => {
      if (!state.watch) return;
      const rows = [
        ["Video ID", state.watch.video_id],
        ["Channel", state.watch.channel || "—"],
        ["Views", state.watch.views || "—"],
        ["Published", state.watch.published || "—"],
        ["Stream Engine", state.resolved?.source || state.playerMode],
        ["Quality", state.activeQuality ? `${state.activeQuality.label} (${state.activeQuality.is_muxed ? "Muxed" : "Adaptive"})` : "Embed"],
        ["SponsorBlock", `${state.segments.length} segments`],
        ["RYD Likes / Raw", `${state.votes?.likes ?? 0} / ${state.votes?.raw_likes ?? 0}`],
        ["RYD Dislikes", `${state.votes?.display_dislikes ?? 0}`],
      ];
      $("aboutBody").innerHTML = rows.map(([k, v]) => `<div class="about-row"><span>${escapeHtml(k)}</span><strong>${escapeHtml(v)}</strong></div>`).join("");
      $("aboutModal").classList.remove("hidden");
    };
    $("blockBtn").onclick = () => state.watch && blockChannel(state.watch.channel_id || "", state.watch.channel, state.watch.channel_avatar);
    $("copyBtn").onclick = async () => {
      if (!state.watch) return;
      await navigator.clipboard?.writeText(`https://www.youtube.com/watch?v=${state.watch.video_id}`).catch(() => {});
      toast("Link copied");
    };
    $("openYtBtn").onclick = () => state.watch && invoke("open_external", { url: `https://www.youtube.com/watch?v=${state.watch.video_id}` });
    $("loadCommentsBtn").onclick = loadComments;
    $("clearHistoryBtn").onclick = async () => { state.library = await invoke("clear_history"); renderLibrary("history"); toast("History cleared"); };
    $("openDownloadsBtn").onclick = () => invoke("open_downloads_dir").catch((e) => toast(String(e)));

    // Mini Player
    $("miniRestore").onclick = (e) => { if (e.target.closest("button")) return; setView("watch", "home"); };
    $("miniPlayBtn").onclick = () => { if (videoEl.paused) videoEl.play().catch(() => {}); else videoEl.pause(); };
    $("miniNextBtn").onclick = playNextRelated;
    $("miniCloseBtn").onclick = () => { stopPrimaryMedia(); state.watch = null; };

    // Shorts Modal
    $("shortsCloseBtn").onclick = closeShortsModal;
    $("shortPrevBtn").onclick = () => openShortAt(state.shortIndex - 1);
    $("shortNextBtn").onclick = () => openShortAt(state.shortIndex + 1);
    $("shortOpenFullBtn").onclick = () => {
      const s = state.shorts[state.shortIndex];
      if (s) openWatch(s.video_id, s);
    };

    // Settings
    document.querySelectorAll(".theme-chip").forEach((b) => { b.onclick = () => saveSettings({ theme: b.dataset.themePick }); });
    document.querySelectorAll("[data-layout-pick]").forEach((b) => { b.onclick = () => saveSettings({ card_layout: b.dataset.layoutPick }); });
    document.querySelectorAll("[data-nav-pick]").forEach((b) => { b.onclick = () => saveSettings({ nav_style: b.dataset.navPick }); });
    $("optGlow").onchange = (e) => saveSettings({ border_glow: e.target.checked });
    $("optLiteMotion").onchange = (e) => saveSettings({ lite_motion: e.target.checked });
    $("optRyd").onchange = (e) => saveSettings({ ryd: e.target.checked });
    $("optSb").onchange = (e) => saveSettings({ sponsorblock: e.target.checked });
    $("optSbAuto").onchange = (e) => saveSettings({ sb_autoskip: e.target.checked });
    $("optAutoplay").onchange = (e) => saveSettings({ autoplay: e.target.checked });
    $("optMusic").onchange = (e) => { saveSettings({ music_mode: e.target.checked }); setMusicMode(e.target.checked); };
    $("optDataSaver").onchange = (e) => saveSettings({ data_saver: e.target.checked });
    $("optQuality").onchange = (e) => saveSettings({ default_quality: parseInt(e.target.value, 10) || 720 });
    $("ariaForm").onsubmit = (e) => {
      e.preventDefault();
      saveSettings({ custom_aria_url: $("ariaUrlInput").value.trim(), custom_aria_key: $("ariaKeyInput").value.trim() });
    };
    $("blockForm").onsubmit = async (e) => {
      e.preventDefault();
      const val = $("blockInput").value.trim();
      if (!val) return;
      $("blockInput").value = "";
      await blockChannel(val, val, null);
    };

    // Keyboard Shortcuts
    window.addEventListener("keydown", (e) => {
      if (e.target.tagName === "INPUT" || e.target.tagName === "TEXTAREA" || e.target.tagName === "SELECT") {
        if (e.key === "Escape") e.target.blur();
        return;
      }
      if (!$("shortsModal").classList.contains("hidden")) {
        if (e.key === "ArrowDown") openShortAt(state.shortIndex + 1);
        else if (e.key === "ArrowUp") openShortAt(state.shortIndex - 1);
        else if (e.key === "Escape") closeShortsModal();
        return;
      }
      if (e.key === "/") { e.preventDefault(); $("searchInput").focus(); }
      else if (e.key === "Escape") { closeModals(); closePlayerPopovers(); if (state.view === "watch") loadFeed(state.category); }
      else if (state.view === "watch" && state.playerMode === "direct") {
        const k = e.key.toLowerCase();
        if (k === " " || k === "k") { e.preventDefault(); if (videoEl.paused) videoEl.play().catch(() => {}); else videoEl.pause(); }
        else if (k === "j") seekTo((videoEl.currentTime || 0) - 10);
        else if (k === "l") seekTo((videoEl.currentTime || 0) + 10);
        else if (k === "m") $("ctrlMute").click();
        else if (k === "t") $("ctrlTheater").click();
        else if (k === "f") toggleFullscreen();
      }
    });
  }

  async function init() {
    bindEvents();
    renderChips();
    try {
      state.library = await invoke("get_library");
    } catch { /* fallback defaults */ }
    applyVisualSettings();
    syncIncognitoUi();
    loadFeed("All");
  }

  init();
})();
