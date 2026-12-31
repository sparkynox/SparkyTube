(() => {
  const CATEGORIES = ["All", "Music", "Gaming", "Tech", "Anime", "News", "Live", "Podcasts"];

  const state = {
    view: "home",
    category: "All",
    searchQuery: "",
    feed: [],
    watch: null,
    votes: null,
    segments: [],
    library: {
      data: {
        history: [],
        saved: [],
        subs: [],
        blacklist: [],
        settings: {
          theme: "mica",
          sponsorblock: true,
          ryd: true,
          autoplay: true,
          data_saver: false,
          sb_categories: ["sponsor", "selfpromo", "intro", "outro", "interaction", "preview"],
        },
      },
      incognito: false,
    },
    theater: false,
  };

  const $ = (id) => document.getElementById(id);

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
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2600);
  }

  function compact(n) {
    if (n >= 10_000_000) return `${Math.floor(n / 1_000_000)}M`;
    if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1).replace(/\.0$/, "")}M`;
    if (n >= 10_000) return `${Math.floor(n / 1_000)}K`;
    if (n >= 1_000) return `${(n / 1_000).toFixed(1).replace(/\.0$/, "")}K`;
    return String(n);
  }

  function fmtSec(s) {
    const tot = Math.max(0, Math.floor(s));
    const m = Math.floor(tot / 60);
    const r = tot % 60;
    return `${m}:${String(r).padStart(2, "0")}`;
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;");
  }

  function applyTheme(theme) {
    document.documentElement.setAttribute("data-theme", theme || "mica");
    document.querySelectorAll(".theme-chip").forEach((b) => {
      b.classList.toggle("active", b.dataset.themePick === (theme || "mica"));
    });
  }

  function syncIncognitoUi() {
    const on = Boolean(state.library.incognito);
    $("incognitoBtn").classList.toggle("active", on);
    $("incognitoLabel").textContent = on ? "Incognito ON" : "Incognito";
  }

  function setView(name, activeNav = name) {
    state.view = name;
    document.querySelectorAll(".view").forEach((v) => v.classList.remove("active"));
    $(`${name}View`).classList.add("active");
    document.querySelectorAll(".nav-item").forEach((b) => {
      b.classList.toggle("active", b.dataset.view === activeNav);
    });
    if (name !== "watch") {
      // Stop background audio cleanly when navigating away from Watch.
      $("playerFrame").src = "about:blank";
    }
    $("content").scrollTop = 0;
  }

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
        renderChips();
        loadFeed(cat);
      };
      bar.appendChild(btn);
    });
  }

  function showSkeletons() {
    $("feedEmpty").classList.add("hidden");
    $("videoGrid").innerHTML = Array.from({ length: 12 }, () => `<div class="skeleton"></div>`).join("");
  }

  function makeVideoCard(item, { compactMode = false } = {}) {
    const card = document.createElement("div");
    card.className = compactMode ? "related-card" : "video-card";
    const meta = [item.channel, item.views, item.published].filter(Boolean).join(" • ");
    const showAvatar = !compactMode && !state.library.data.settings.data_saver && item.channel_avatar;
    card.innerHTML = `
      <div class="thumb-wrap">
        <img src="${escapeHtml(item.thumbnail)}" loading="lazy" alt="" />
        ${item.duration ? `<span class="duration-badge ${item.is_live ? "live" : ""}">${escapeHtml(item.duration)}</span>` : ""}
        ${compactMode ? "" : `<div class="card-quick">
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
      if (act === "save") {
        e.stopPropagation();
        await toggleSave(item);
        return;
      }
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
    $("feedBanner").classList.add("hidden");
    showSkeletons();
    try {
      const items = await invoke("get_feed", { category });
      state.feed = items;
      renderVideoGrid(items, "No videos returned. Try another category or refresh.");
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
    renderChips();
    setView("feed", "home");
    $("searchHeading").classList.remove("hidden");
    $("searchHeading").textContent = `Search results for “${q}”`;
    showSkeletons();
    try {
      const items = await invoke("search_videos", { query: q });
      state.feed = items;
      renderVideoGrid(items, "No matching videos found.");
    } catch (err) {
      $("videoGrid").innerHTML = "";
      $("feedEmpty").classList.remove("hidden");
      $("feedEmpty").textContent = `Search failed: ${err}`;
    }
  }

  function renderVideoGrid(items, emptyMsg) {
    const grid = $("videoGrid");
    grid.innerHTML = "";
    if (!items || items.length === 0) {
      $("feedEmpty").classList.remove("hidden");
      $("feedEmpty").textContent = emptyMsg;
      return;
    }
    $("feedEmpty").classList.add("hidden");
    items.forEach((it) => grid.appendChild(makeVideoCard(it)));
  }

  function loadEmbed(videoId, startSec = 0) {
    const start = startSec > 0 ? `&start=${Math.floor(startSec)}` : "";
    $("playerFrame").src = `https://www.youtube-nocookie.com/embed/${encodeURIComponent(videoId)}?autoplay=1&rel=0&modestbranding=1${start}`;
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

    const ytLikes = w.like_count && w.like_count !== "0" ? w.like_count : null;
    const rydLikes = state.votes?.likes > 0 ? compact(state.votes.likes) : null;
    const rydRawLikes = state.votes?.raw_likes > 0 ? compact(state.votes.raw_likes) : null;
    const likeLabel = rydLikes || ytLikes || rydRawLikes;
    $("likeBtn").textContent = likeLabel ? `Like · ${likeLabel}` : "Like";

    const dCount = state.votes?.display_dislikes > 0 ? compact(state.votes.display_dislikes) : null;
    $("dislikeBtn").textContent = dCount ? `Dislike · ${dCount}` : "Dislike";

    const lNum = state.votes?.display_likes || 0;
    const dNum = state.votes?.display_dislikes || 0;
    const total = lNum + dNum;
    if (total > 0) {
      const pct = Math.round((lNum / total) * 100);
      $("ratioWrap").classList.remove("hidden");
      $("ratioFill").style.width = `${pct}%`;
      $("ratioLabel").textContent = `${pct}% liked (RYD)`;
    } else {
      $("ratioWrap").classList.add("hidden");
    }
  }

  async function openWatch(videoId, seed = null) {
    setView("watch");
    state.votes = null;
    state.segments = [];
    state.watch = {
      video_id: videoId,
      title: seed?.title || "Loading…",
      channel: seed?.channel || "—",
      channel_id: seed?.channel_id || null,
      channel_avatar: seed?.channel_avatar || null,
      subscribers: "",
      views: seed?.views || "",
      published: seed?.published || "",
      like_count: null,
      description: "",
      related: [],
      comments_token: null,
    };

    loadEmbed(videoId, 0);
    $("watchTitle").textContent = state.watch.title;
    $("watchChannel").textContent = state.watch.channel;
    $("watchSubs").textContent = "";
    $("watchStats").textContent = [state.watch.views, state.watch.published].filter(Boolean).join(" • ");
    $("watchDesc").textContent = "";
    $("commentsList").innerHTML = "";
    $("loadCommentsBtn").classList.remove("hidden");
    $("sbBar").classList.add("hidden");
    $("relatedList").innerHTML = "";
    updateWatchActionStates();

    if (seed && !state.library.incognito) {
      state.library = await invoke("record_history", {
        entry: {
          video_id: videoId,
          title: seed.title || videoId,
          channel: seed.channel || "",
          channel_id: seed.channel_id || null,
          thumbnail: seed.thumbnail || `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
          duration: seed.duration || "",
          watched_at: 0,
        },
      }).catch(() => state.library);
    }

    const s = state.library.data.settings;
    const watchPromise = invoke("get_watch", { videoId });
    const rydPromise = s.ryd ? invoke("get_ryd", { videoId }).catch(() => null) : Promise.resolve(null);
    const sbPromise = s.sponsorblock
      ? invoke("get_sponsorblock", { videoId, categories: s.sb_categories }).catch(() => [])
      : Promise.resolve([]);

    try {
      const info = await watchPromise;
      if (state.watch?.video_id !== videoId) return;
      state.watch = info;
      $("watchTitle").textContent = info.title || seed?.title || videoId;
      $("watchChannel").textContent = info.channel || "—";
      $("watchSubs").textContent = info.subscribers || "";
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
        state.library = await invoke("record_history", {
          entry: {
            video_id: videoId,
            title: info.title,
            channel: info.channel || "",
            channel_id: info.channel_id || null,
            thumbnail: `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
            duration: seed?.duration || "",
            watched_at: 0,
          },
        }).catch(() => state.library);
      }
    } catch (err) {
      toast(`Watch info error: ${err}`);
    }

    const votes = await rydPromise;
    if (state.watch?.video_id === videoId) {
      state.votes = votes;
      updateWatchActionStates();
    }

    const segments = await sbPromise;
    if (state.watch?.video_id === videoId && Array.isArray(segments) && segments.length > 0) {
      state.segments = segments;
      const sb = $("sbBar");
      sb.innerHTML = "";
      sb.classList.remove("hidden");
      segments.forEach((seg) => {
        const b = document.createElement("button");
        b.className = "sb-pill";
        b.textContent = `Skip ${seg.category} (${fmtSec(seg.start)}–${fmtSec(seg.end)})`;
        b.onclick = () => {
          loadEmbed(videoId, seg.end);
          toast(`Skipped ${seg.category} to ${fmtSec(seg.end)}`);
        };
        sb.appendChild(b);
      });
    }
  }

  async function loadComments() {
    const tok = state.watch?.comments_token;
    if (!tok) return;
    $("loadCommentsBtn").disabled = true;
    $("loadCommentsBtn").textContent = "Loading…";
    try {
      const list = await invoke("get_comments", { token: tok });
      const box = $("commentsList");
      box.innerHTML = "";
      if (!list.length) {
        box.innerHTML = `<div class="muted">No comments available.</div>`;
      } else {
        list.forEach((c) => {
          const el = document.createElement("div");
          el.className = "comment-item";
          el.innerHTML = `
            ${c.avatar && !state.library.data.settings.data_saver ? `<img class="avatar-sm" src="${escapeHtml(c.avatar)}" loading="lazy" alt="" />` : ""}
            <div>
              <div class="comment-author">${escapeHtml(c.author)}<span class="comment-time">${escapeHtml(c.published)}</span></div>
              <div class="comment-text">${escapeHtml(c.text)}</div>
              ${c.likes ? `<div class="comment-likes">👍 ${escapeHtml(c.likes)}</div>` : ""}
            </div>
          `;
          box.appendChild(el);
        });
      }
      $("loadCommentsBtn").classList.add("hidden");
    } catch (err) {
      toast(`Comments error: ${err}`);
    } finally {
      $("loadCommentsBtn").disabled = false;
      $("loadCommentsBtn").textContent = "Load comments";
    }
  }

  async function toggleSave(item) {
    if (state.library.incognito) {
      toast("Blocked in Incognito Mode");
      return;
    }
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
    state.library = await invoke("block_channel", {
      channel: { channel_id: channelId, name: name || channelId, avatar },
    });
    state.feed = state.feed.filter((c) => c.channel_id !== channelId && c.channel !== name);
    renderVideoGrid(state.feed, "No videos remaining.");
    renderBlacklist();
    toast(`Blocked ${name || channelId}`);
  }

  function renderLibrary(tab) {
    setView("library", tab);
    const body = $("libraryBody");
    body.innerHTML = "";
    $("clearHistoryBtn").classList.toggle("hidden", tab !== "history");
    const titleMap = { history: "Watch History", saved: "Saved Videos", subs: "Local Subscriptions" };
    $("libraryTitle").textContent = titleMap[tab] || "Library";

    if (tab === "subs") {
      const subs = state.library.data.subs;
      if (!subs.length) {
        body.innerHTML = `<div class="empty-state">No local subscriptions yet. Subscribe on any Watch page!</div>`;
        return;
      }
      const grid = document.createElement("div");
      grid.className = "sub-grid";
      subs.forEach((ch) => {
        const el = document.createElement("div");
        el.className = "sub-card";
        el.innerHTML = `
          ${ch.avatar ? `<img class="avatar-lg" src="${escapeHtml(ch.avatar)}" alt="" />` : `<div class="avatar-lg"></div>`}
          <div style="min-width:0;flex:1;">
            <div class="card-title">${escapeHtml(ch.name)}</div>
            <div class="card-meta">Click to search videos</div>
          </div>
          <button class="pill-btn danger-soft" data-unsub="1">Remove</button>
        `;
        el.onclick = async (e) => {
          if (e.target?.dataset?.unsub) {
            state.library = await invoke("toggle_sub", { channel: ch });
            renderLibrary("subs");
            return;
          }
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

  function renderSettings() {
    setView("settings");
    const s = state.library.data.settings;
    applyTheme(s.theme);
    $("optRyd").checked = Boolean(s.ryd);
    $("optSb").checked = Boolean(s.sponsorblock);
    $("optAutoplay").checked = Boolean(s.autoplay);
    $("optDataSaver").checked = Boolean(s.data_saver);
    renderBlacklist();
  }

  function renderBlacklist() {
    const list = state.library.data.blacklist;
    $("blacklistCount").textContent = `${list.length} blocked`;
    const body = $("blacklistBody");
    body.innerHTML = "";
    if (!list.length) {
      body.innerHTML = `<span class="muted">No channels blocked.</span>`;
      return;
    }
    list.forEach((b) => {
      const pill = document.createElement("span");
      pill.className = "blocked-pill";
      pill.innerHTML = `${escapeHtml(b.name || b.channel_id)} <button title="Unhide">×</button>`;
      pill.querySelector("button").onclick = async () => {
        state.library = await invoke("unblock_channel", { idOrName: b.channel_id || b.name });
        renderBlacklist();
        toast(`Unblocked ${b.name || b.channel_id}`);
      };
      body.appendChild(pill);
    });
  }

  async function saveSettings(patch) {
    const next = { ...state.library.data.settings, ...patch };
    state.library = await invoke("update_settings", { settings: next });
    applyTheme(state.library.data.settings.theme);
    toast("Settings saved");
  }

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

  function bindEvents() {
    $("brandHome").onclick = () => {
      state.searchQuery = "";
      $("searchInput").value = "";
      renderChips();
      loadFeed(state.category);
    };
    $("searchForm").onsubmit = (e) => {
      e.preventDefault();
      runSearch($("searchInput").value);
    };
    $("refreshBtn").onclick = () => {
      if (state.searchQuery) runSearch(state.searchQuery);
      else loadFeed(state.category);
    };
    $("incognitoBtn").onclick = async () => {
      const on = await invoke("toggle_incognito");
      state.library.incognito = on;
      syncIncognitoUi();
      toast(on ? "Incognito ON (resets on restart)" : "Incognito OFF");
    };
    document.querySelectorAll(".nav-item").forEach((b) => {
      b.onclick = () => {
        const v = b.dataset.view;
        if (v === "home") loadFeed(state.category);
        else if (v === "settings") renderSettings();
        else renderLibrary(v);
      };
    });
    $("subBtn").onclick = async () => {
      if (!state.watch?.channel_id) { toast("Channel ID unavailable"); return; }
      if (state.library.incognito) { toast("Blocked in Incognito Mode"); return; }
      state.library = await invoke("toggle_sub", {
        channel: { channel_id: state.watch.channel_id, name: state.watch.channel, avatar: state.watch.channel_avatar },
      });
      updateWatchActionStates();
    };
    $("likeBtn").onclick = () => toast("Sign-in actions are disabled on anonymous Win11 build");
    $("dislikeBtn").onclick = () => toast("Dislike count powered by Return YouTube Dislike");
    $("saveBtn").onclick = () => state.watch && toggleSave({
      video_id: state.watch.video_id,
      title: state.watch.title,
      channel: state.watch.channel,
      channel_id: state.watch.channel_id,
      thumbnail: `https://i.ytimg.com/vi/${state.watch.video_id}/hqdefault.jpg`,
      duration: "",
    });
    $("blockBtn").onclick = () => state.watch && blockChannel(state.watch.channel_id || "", state.watch.channel, state.watch.channel_avatar);
    $("theaterBtn").onclick = () => {
      state.theater = !state.theater;
      $("watchLayout").classList.toggle("theater", state.theater);
    };
    $("fullscreenBtn").onclick = toggleFullscreen;
    $("copyBtn").onclick = async () => {
      if (!state.watch) return;
      const url = `https://www.youtube.com/watch?v=${state.watch.video_id}`;
      await navigator.clipboard?.writeText(url).catch(() => {});
      toast("Link copied");
    };
    $("openYtBtn").onclick = () => state.watch && invoke("open_external", { url: `https://www.youtube.com/watch?v=${state.watch.video_id}` });
    $("loadCommentsBtn").onclick = loadComments;
    $("clearHistoryBtn").onclick = async () => {
      state.library = await invoke("clear_history");
      renderLibrary("history");
      toast("History cleared");
    };
    document.querySelectorAll(".theme-chip").forEach((b) => {
      b.onclick = () => saveSettings({ theme: b.dataset.themePick });
    });
    $("optRyd").onchange = (e) => saveSettings({ ryd: e.target.checked });
    $("optSb").onchange = (e) => saveSettings({ sponsorblock: e.target.checked });
    $("optAutoplay").onchange = (e) => saveSettings({ autoplay: e.target.checked });
    $("optDataSaver").onchange = (e) => saveSettings({ data_saver: e.target.checked });
    $("blockForm").onsubmit = async (e) => {
      e.preventDefault();
      const val = $("blockInput").value.trim();
      if (!val) return;
      $("blockInput").value = "";
      await blockChannel(val, val, null);
    };

    window.addEventListener("keydown", (e) => {
      if (e.target.tagName === "INPUT" || e.target.tagName === "TEXTAREA") {
        if (e.key === "Escape") e.target.blur();
        return;
      }
      if (e.key === "/") {
        e.preventDefault();
        $("searchInput").focus();
      } else if (e.key.toLowerCase() === "t" && state.view === "watch") {
        $("theaterBtn").click();
      } else if (e.key.toLowerCase() === "f" && state.view === "watch") {
        toggleFullscreen();
      } else if (e.key === "Escape" && state.view === "watch") {
        loadFeed(state.category);
      }
    });
  }

  async function init() {
    bindEvents();
    renderChips();
    try {
      state.library = await invoke("get_library");
      applyTheme(state.library.data.settings.theme);
      syncIncognitoUi();
    } catch {
      applyTheme("mica");
    }
    loadFeed("All");
  }

  init();
})();
