/*
 * SparkyTube content-script equivalent.
 * Runs continuously inside the WebView page context (injected via
 * evaluateJavascript on every page load + SPA navigation).
 *
 * Responsibilities:
 *   1. Apply the always-on CSS layer (backup, in case the native-injected
 *      <style> tag from MainActivity hasn't landed yet on a fast page swap).
 *      Full styling lives in assets/injected.css -- MainActivity injects
 *      that file's contents directly, this is a lightweight fallback subset
 *      covering just the chrome-hiding + ad-hiding rules so nothing flashes
 *      unstyled before the native injection lands.
 *   2. Watch for the <video> element YouTube creates for playback and
 *      report its state to the native side via SparkyBridge (secondary
 *      trigger -- MainActivity's URL polling is the primary one).
 *   3. Backstop: if an ad slot ever slips past network-level blocking,
 *      mute AND visually hide it (not just mute) so nothing shows.
 *   4. Expose __sparkyPlayNext() so native can advance to the next video
 *      (autoplay/up-next click) when ExoPlayer finishes a video.
 *   5. Override the Page Visibility API (document.hidden/visibilityState)
 *      so it always reports "visible" -- Chromium sets document.hidden=true
 *      the moment the Activity backgrounds, REGARDLESS of whether JS timers
 *      are still running. YouTube's related-videos list (which autoplay and
 *      pre-caching both depend on) is lazy-loaded behind an
 *      IntersectionObserver/visibility check, so without this override that
 *      list silently never populates while minimized or on the lock screen
 *      -- exactly the "no suggestions, video loops" symptom.
 */
(function () {
  if (window.__sparkyTubeInit) return;
  window.__sparkyTubeInit = true;

  try {
    Object.defineProperty(document, 'hidden', { get: function () { return false; }, configurable: true });
    Object.defineProperty(document, 'visibilityState', { get: function () { return 'visible'; }, configurable: true });
    // Stop the visibilitychange event itself from telling page JS otherwise.
    document.addEventListener('visibilitychange', function (e) {
      e.stopImmediatePropagation();
    }, true);
  } catch (e) { /* if the browser won't let us redefine these, we just fall back to default behavior */ }

  var CHROME_HIDE_CSS = [
    'ytm-mobile-topbar-renderer','ytm-mobile-topbar-logo-renderer','#header',
    '.mobile-topbar-header','ytm-topbar-menu-button-renderer','ytm-searchbox',
    'tp-yt-app-toolbar','ytm-app-bar-view-model','.ytm-open-in-app-button',
    'ytm-open-in-app-button-renderer','ytm-you-are-here-renderer',
    'ytm-install-app-banner-renderer','ytm-app-promo-renderer',
    'ytm-pivot-bar-renderer','ytm-tabbed-page-header-renderer',
    'ytm-feed-filter-chip-bar-renderer',
    'ytm-chip-cloud-renderer','ytm-chip-cloud-chip-renderer',
    'yt-chip-cloud-renderer','yt-chip-cloud-chip-renderer'
  ].join(',') + '{display:none !important; height:0 !important;}';

  var AD_HIDE_CSS = [
    'ytd-promoted-sparkles-web-renderer','ytd-display-ad-renderer',
    'ytd-in-feed-ad-layout-renderer','ytd-ad-slot-renderer',
    'ytd-companion-slot-renderer','ytd-statement-banner-renderer',
    'ytd-mealbar-promo-renderer','ytm-companion-slot-renderer',
    'ytm-promoted-sparkles-web-renderer','ytm-in-feed-ad-layout-renderer',
    '#masthead-ad','.video-ads.ytp-ad-module'
  ].join(',') + '{display:none !important; height:0 !important; visibility:hidden !important;}';

  // Collapses YouTube's ENTIRE player container (not just the <video> tag)
  // once native ExoPlayer takes over -- the container renders its own
  // poster/background frame independent of the video element's own
  // opacity, which was the leftover black/thumbnail gap under the
  // ExoPlayer overlay.
  var NATIVE_ACTIVE_CSS =
    'body.sparkytube-native-active .html5-video-player,' +
    'body.sparkytube-native-active #player-container-id,' +
    'body.sparkytube-native-active #player-container,' +
    'body.sparkytube-native-active ytd-player,' +
    'body.sparkytube-native-active ytm-inline-player-renderer,' +
    'body.sparkytube-native-active video' +
    // hidden but not collapsed to nothing: a 0px player gets paused by youtube's own
    // visibility checks after a few seconds, and then history only counts those seconds.
    // fixed + tiny + transparent takes it out of the page flow (no gap) and keeps it "visible"
    '{opacity:0 !important; pointer-events:none !important; position:fixed !important; top:0 !important; left:0 !important;' +
    ' width:2px !important; height:2px !important; min-height:0 !important; max-height:2px !important; overflow:hidden !important; z-index:-1 !important;}';

  function injectCssOnce() {
    if (document.getElementById('sparkytube-style')) return;
    var style = document.createElement('style');
    style.id = 'sparkytube-style';
    style.textContent =
      CHROME_HIDE_CSS + AD_HIDE_CSS + NATIVE_ACTIVE_CSS +
      'html,body{background-color:#0A0A0A !important;}';
    document.documentElement.appendChild(style);
  }

  // Text-based backstop for feed-level "Sponsored" ad cards. CSS renderer-tag
  // selectors (AD_HIDE_CSS above) break whenever YouTube renames a
  // component; walking up from the visible "Sponsored" label text to its
  // containing feed-item card is more resilient since that label is what
  // users (and ad policy) actually require to stay visible-or-removed,
  // not a specific tag name.
  function hideSponsoredCards() {
    var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    var node;
    while ((node = walker.nextNode())) {
      var text = node.nodeValue;
      if (!text || text.indexOf('Sponsored') === -1) continue;
      var el = node.parentElement;
      // Walk up to the nearest feed-item-shaped ancestor (a handful of
      // levels is enough on YouTube's mobile DOM) and hide that whole card.
      var card = el;
      for (var i = 0; i < 6 && card; i++) {
        var tag = card.tagName ? card.tagName.toLowerCase() : '';
        if (tag.indexOf('rich-item') !== -1 || tag.indexOf('renderer') !== -1) {
          card.style.display = 'none';
          card.style.height = '0';
          break;
        }
        card = card.parentElement;
      }
    }
  }

  function isAdShowing() {
    var player = document.querySelector('.html5-video-player');
    return !!(player && player.classList.contains('ad-showing'));
  }

  // The background <video> element must ALWAYS stay muted -- it plays
  // continuously now (for real watch-history tracking, see
  // disableNativeAutoplay's doc comment), not just paused as before. The
  // old restoreVideoIfAdGone() logic used to un-mute the video once an ad
  // ended, which made sense back when muting was only a temporary ad
  // countermeasure -- but now that this player runs 24/7 in the
  // background, un-muting it after an ad is exactly backwards: any ad
  // that manages to start playing (even briefly, before the skip button
  // appears) would audibly play until the next un-mute-undo tick. This
  // enforces muted=true unconditionally on every poll tick instead.
  // age-restricted videos are played by youtube's own page (the app opens it with sparky_web=1),
  // that one has to keep its sound and its own pause/play
  function webSound() {
    return window.location.search.indexOf('sparky_web=1') !== -1;
  }

  function enforceAlwaysMuted(video) {
    if (!video || webSound()) return;
    if (!video.muted) video.muted = true;
    if (video.volume !== 0) video.volume = 0;
  }

  // The hidden web player is only there so youtube records a real watch in history, and
  // that needs it to actually keep playing. youtube (or the webview) sometimes pauses it a
  // few seconds in, so every poll tick it gets pushed back to playing, except when it
  // finished on its own or the native player is paused (then history shouldn't move either).
  var webHold = false;
  window.__sparkyWebHold = function (hold) {
    webHold = !!hold;
    var v = document.querySelector('video');
    if (v && webHold && !v.paused) v.pause();
  };

  function keepWebVideoPlaying(video) {
    if (!video || webHold || video.ended || video.__sparkyEnded) return;
    if (!document.body || !document.body.classList.contains('sparkytube-native-active')) return;
    if (video.paused && video.readyState > 0) {
      video.muted = true;
      var p = video.play();
      if (p && p.catch) p.catch(function () { /* blocked for now, next tick tries again */ });
    }
  }

  function tryAdBackstop() {
    if (!isAdShowing()) return;
    var skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern');
    if (skipBtn) {
      skipBtn.click();
      return;
    }
    var video = document.querySelector('video');
    if (video) {
      video.muted = true;
      video.style.opacity = '0';
      video.__sparkyForceHidden = true;
    }
  }

  function restoreVideoIfAdGone(video) {
    if (!video) return;
    if (!isAdShowing() && video.__sparkyForceHidden) {
      video.style.opacity = '';
      video.__sparkyForceHidden = false;
    }
  }

  // Mix/playlist "next track" resolution that survives the user closing
  // the playlist panel to read comments etc. Reading the panel DOM live
  // (old approach) broke the moment the panel wasn't open, since YouTube
  // only keeps ytm-playlist-panel-video-renderer rows mounted while the
  // panel itself is expanded -- collapsed panel meant findMixNextHref()
  // found nothing and silently fell through to a homepage-style related
  // video instead of the next Mix track. Fix: snapshot the full ordered
  // track list (and the list= id it belongs to) into sessionStorage the
  // moment the panel IS present in the DOM, then always resolve "next"
  // from that cached list keyed by list id -- independent of whether the
  // panel is currently open, closed, or scrolled off.
  var MIX_CACHE_KEY = 'sparkytube_mix_cache';

  function getListIdFromUrl(url) {
    var match = (url || window.location.href).match(/[?&]list=([a-zA-Z0-9_-]+)/);
    return match ? match[1] : null;
  }

  function snapshotMixPanelIfPresent() {
    var panel = document.querySelector('ytm-playlist-panel-renderer');
    if (!panel) return;
    var listId = getListIdFromUrl();
    if (!listId) return;

    var rows = panel.querySelectorAll('ytm-playlist-panel-video-renderer');
    if (!rows.length) return;

    var ids = [];
    for (var i = 0; i < rows.length; i++) {
      var link = rows[i].querySelector('a');
      var id = link ? extractVideoIdFromHref(link.href) : null;
      if (id) ids.push(id);
    }
    if (!ids.length) return;

    try {
      sessionStorage.setItem(MIX_CACHE_KEY, JSON.stringify({ listId: listId, ids: ids }));
    } catch (e) { /* sessionStorage unavailable -- Mix autoplay just falls back to related videos */ }
  }

  // Returns the next video ID in the currently-playing Mix, using the
  // cached ordered list keyed by the URL's list= id (works whether or not
  // the panel is currently expanded), or null if there's no cache for
  // this Mix yet or the current video isn't found in it (e.g. very first
  // load, before any panel snapshot happened -- __sparkyPlayNext falls
  // back to the live panel/related-video checks in that case).
  function findMixNextVideoId() {
    var listId = getListIdFromUrl();
    if (!listId) return null;
    var cached;
    try {
      cached = JSON.parse(sessionStorage.getItem(MIX_CACHE_KEY) || 'null');
    } catch (e) { return null; }
    if (!cached || cached.listId !== listId) return null;

    var currentId = (window.location.href.match(/[?&]v=([a-zA-Z0-9_-]{11})/) || [])[1];
    var idx = cached.ids.indexOf(currentId);
    if (idx === -1 || idx === cached.ids.length - 1) return null;
    return cached.ids[idx + 1];
  }

  // Live-DOM fallback for the very first video of a Mix, before any
  // snapshot exists yet -- same logic as before, just demoted to a
  // fallback rather than the primary path.
  function findMixNextHref() {
    var panel = document.querySelector('ytm-playlist-panel-renderer');
    if (!panel) return null;
    var current = panel.querySelector(
      'ytm-playlist-panel-video-renderer[selected], ' +
      'ytm-playlist-panel-video-renderer.selected, ' +
      'ytm-playlist-panel-video-renderer[aria-selected="true"]'
    );
    var nextRow = current
      ? current.nextElementSibling
      : panel.querySelector('ytm-playlist-panel-video-renderer');
    while (nextRow && nextRow.tagName !== 'YTM-PLAYLIST-PANEL-VIDEO-RENDERER') {
      nextRow = nextRow.nextElementSibling;
    }
    var link = nextRow ? nextRow.querySelector('a') : null;
    return link ? link.href : null;
  }

  // Called from native (MainActivity) when ExoPlayer finishes the current
  // video, to advance to the next one the same way a real user would:
  // click YouTube's own autoplay "up next" card, the next track in a
  // Mix/playlist (from cache, so it works even with the panel closed),
  // or the first related video (in that priority order).
  window.__sparkyPlayNext = function () {
    var currentId = (window.location.href.match(/[?&]v=([a-zA-Z0-9_-]{11})/) || [])[1];

    function videoIdFromHref(href) {
      if (!href) return null;
      var m = href.match(/[?&]v=([a-zA-Z0-9_-]{11})/);
      return m ? m[1] : null;
    }

    // ytp-* classes are desktop/embed player UI -- on m.youtube.com these
    // elements are usually absent, but when an embedded player frame IS
    // present it can carry a stale href still pointing at the CURRENT
    // video (observed as "URL changes but the same video keeps looping"):
    // clicking it just reloads the same watch page. Skip any candidate
    // whose own href resolves back to currentId instead of blindly
    // clicking the first DOM match.
    var autoplayCard = document.querySelector(
      '.ytp-autonav-endscreen-upnext-container a, ' +
      '.ytp-videowall-still, ' +
      'a.ytp-next-button'
    );
    if (autoplayCard) {
      var cardId = videoIdFromHref(autoplayCard.href);
      if (!cardId || cardId !== currentId) {
        autoplayCard.click();
        return true;
      }
    }
    var mixNextId = findMixNextVideoId();
    if (mixNextId && mixNextId !== currentId) {
      var listId = getListIdFromUrl();
      window.location.href = 'https://m.youtube.com/watch?v=' + mixNextId +
        (listId ? '&list=' + listId : '');
      return true;
    }
    var mixNextHref = findMixNextHref();
    if (mixNextHref && videoIdFromHref(mixNextHref) !== currentId) {
      window.location.href = mixNextHref;
      return true;
    }
    var relatedCandidates = document.querySelectorAll(
      'ytm-compact-video-renderer a, ' +
      'ytm-video-with-context-renderer a'
    );
    for (var i = 0; i < relatedCandidates.length; i++) {
      var href = relatedCandidates[i].href;
      if (href && videoIdFromHref(href) !== currentId) {
        window.location.href = href;
        return true;
      }
    }
    return false;
  };

  // Predicts which video __sparkyPlayNext would advance to, WITHOUT
  // clicking/navigating -- used for pre-caching. Same selector priority
  // as __sparkyPlayNext so the prediction actually matches what autoplay
  // will pick. Returns an 11-char YouTube video ID, or null if nothing
  // resolvable yet (e.g. related list hasn't loaded).
  function extractVideoIdFromHref(href) {
    if (!href) return null;
    var watchMatch = href.match(/[?&]v=([a-zA-Z0-9_-]{11})/);
    if (watchMatch) return watchMatch[1];
    var shortsMatch = href.match(/\/shorts\/([a-zA-Z0-9_-]{11})/);
    if (shortsMatch) return shortsMatch[1];
    return null;
  }

  window.__sparkyPredictNextVideoId = function () {
    var currentId = (window.location.href.match(/[?&]v=([a-zA-Z0-9_-]{11})/) || [])[1];

    var autoplayCard = document.querySelector(
      '.ytp-autonav-endscreen-upnext-container a, ' +
      '.ytp-videowall-still, ' +
      'a.ytp-next-button'
    );
    var fromAutoplay = autoplayCard ? extractVideoIdFromHref(autoplayCard.href) : null;
    if (fromAutoplay && fromAutoplay !== currentId) return fromAutoplay;

    var fromMixCache = findMixNextVideoId();
    if (fromMixCache && fromMixCache !== currentId) return fromMixCache;

    var fromMixLive = extractVideoIdFromHref(findMixNextHref());
    if (fromMixLive && fromMixLive !== currentId) return fromMixLive;

    var relatedCandidates = document.querySelectorAll(
      'ytm-compact-video-renderer a, ' +
      'ytm-video-with-context-renderer a'
    );
    for (var i = 0; i < relatedCandidates.length; i++) {
      var candidateId = extractVideoIdFromHref(relatedCandidates[i].href);
      if (candidateId && candidateId !== currentId) return candidateId;
    }
    return null;
  };

  // Scrapes the related-videos list straight from the watch page's own
  // DOM -- YouTube already rendered this data (title, channel, duration,
  // thumbnail) to show its own related-videos UI, so this reads it
  // instead of making a second network request the way the
  // NewPipeExtractor fallback (fetchRelatedVideos in StreamExtractor.kt)
  // has to. Only works while the WebView is actually sitting on this
  // video's watch page with the related list rendered -- returns an
  // empty array otherwise, letting the native side fall back to
  // NewPipeExtractor when that's the case (mini-player showing a
  // different page, list not loaded yet, etc.).
  window.__sparkyGetRelatedVideosJson = function () {
    var rows = document.querySelectorAll(
      'ytm-compact-video-renderer, ytm-video-with-context-renderer'
    );
    var results = [];
    for (var i = 0; i < rows.length; i++) {
      var row = rows[i];
      var link = row.querySelector('a');
      var videoId = link ? extractVideoIdFromHref(link.href) : null;
      if (!videoId) continue;

      results.push({
        videoId: videoId,
        title: extractRowTitle(row, link),
        uploaderName: extractRowChannel(row),
        durationText: extractRowDuration(row),
        thumbnailUrl: extractRowThumbnail(row)
      });
    }
    return JSON.stringify(results);
  };

  // Tries each selector in order, returns the first element found (or
  // null if none match) -- used throughout the feed scraper so a single
  // YouTube markup change doesn't blank out a whole field, just falls
  // through to the next known pattern.
  function queryFirst(root, selectors) {
    for (var i = 0; i < selectors.length; i++) {
      var el = root.querySelector(selectors[i]);
      if (el) return el;
    }
    return null;
  }

  function extractRowTitle(row, link) {
    var titleEl = queryFirst(row, [
      '.yt-core-attributed-string',
      'h3',
      '.video-title',
      '[id="video-title"]'
    ]);
    if (titleEl && titleEl.textContent.trim()) return titleEl.textContent.trim();
    // aria-label/title attributes are accessibility metadata YouTube
    // renders consistently regardless of which CSS class names are in
    // fashion this month -- a much more stable fallback than any
    // particular class selector.
    if (link) {
      var aria = link.getAttribute('aria-label') || link.getAttribute('title');
      if (aria) return aria.trim();
    }
    return '';
  }

  function extractRowChannel(row) {
    var channelEl = queryFirst(row, [
      '.ytm-channel-name',
      '.yt-core-attributed-string--link-inherit-color',
      '[class*="channel-name"]',
      '[class*="byline"]'
    ]);
    return channelEl ? channelEl.textContent.trim() : '';
  }

  function extractRowDuration(row) {
    var durationEl = queryFirst(row, [
      '.badge-shape-wiz__text',
      '.ytm-thumbnail-overlay-time-status-renderer',
      '[class*="time-status"]',
      '[aria-label*=":"]'
    ]);
    return durationEl ? durationEl.textContent.trim() : '';
  }

  function extractRowViews(row) {
    var viewsEl = queryFirst(row, [
      '.yt-content-metadata-view-model-wiz__metadata-text',
      '.ytm-video-metadata-renderer',
      '[class*="metadata-text"]'
    ]);
    return viewsEl ? viewsEl.textContent.trim() : '';
  }

  function extractRowThumbnail(row) {
    var thumbEl = row.querySelector('img');
    if (!thumbEl) return '';
    // Lazy-loaded thumbnails often sit in data-src until they scroll into
    // view; src can be a placeholder/blank data URI until then, so
    // data-src is checked FIRST here (opposite priority from the related-
    // videos panel, which scrapes rows already fully on-screen and
    // therefore already real-src'd).
    return thumbEl.getAttribute('data-src') || thumbEl.src || '';
  }

  // Generic feed scraper for Home / Search / Subscriptions -- the native
  // Home/Search/Subs screens use this instead of the WebView's own
  // rendering, reading whatever YouTube already loaded into the DOM.
  // Covers both card-grid rows (ytm-rich-item-renderer, what the Home
  // feed uses) and compact list rows (ytm-video-with-context-renderer,
  // what Search results and Subscriptions use) with one function, since
  // the underlying video info (id/title/channel/duration/thumbnail) is
  // the same shape either way.
  //
  // sinceIndex lets the native side ask for "everything after what I
  // already have" rather than re-parsing and re-sending the whole DOM on
  // every scroll tick -- native tracks how many items it already
  // received and passes that count back in.
  window.__sparkyGetFeedVideosJson = function (sinceIndex) {
    var rows = document.querySelectorAll(
      'ytm-rich-item-renderer, ytm-video-with-context-renderer, ytm-compact-video-renderer, ' +
      'ytm-shorts-lockup-view-model, ytm-radio-renderer, ytm-compact-playlist-renderer, ytm-playlist-renderer'
    );
    var results = [];
    var startAt = typeof sinceIndex === 'number' ? sinceIndex : 0;

    for (var i = startAt; i < rows.length; i++) {
      var row = rows[i];
      var link = row.querySelector('a');
      var href = link ? link.href : null;
      var videoId = extractVideoIdFromHref(href);

      // Mix (Radio) and Playlist cards often link straight to
      // /playlist?list=... or a watch link with only a `list=` param and
      // no bare `v=` for the first track -- extractVideoIdFromHref
      // returns null for those, and the row used to just get silently
      // dropped here (`continue`), which is why tapping a Mix/Playlist
      // card in the feed sometimes did nothing: the card was visible
      // (still WebView-rendered leftover DOM) but never actually made it
      // into the native feed list at all, so there was no native click
      // target wired up for it. Now these fall back to using the raw
      // href + a list= id instead of being skipped.
      var listMatch = href ? href.match(/[?&]list=([a-zA-Z0-9_-]+)/) : null;
      var listId = listMatch ? listMatch[1] : null;
      if (!videoId && !listId) continue;

      results.push({
        videoId: videoId,
        listId: listId,
        href: href,
        title: extractRowTitle(row, link),
        uploaderName: extractRowChannel(row),
        durationText: extractRowDuration(row),
        thumbnailUrl: extractRowThumbnail(row),
        viewsText: extractRowViews(row)
      });
    }
    return JSON.stringify({ items: results, totalRowsSeen: rows.length });
  };

  // Scrolls the (invisible, background) WebView itself so YouTube's own
  // infinite-scroll loads more items -- the whole point of running
  // m.youtube.com in the background at all: native scrolling drives this
  // to keep the feed's underlying data fresh, even though the user never
  // sees this WebView directly. Scrolls by a fraction of the page height
  // rather than a fixed pixel count so it behaves consistently across
  // different screen sizes.
  window.__sparkyScrollFeed = function () {
    window.scrollBy(0, window.innerHeight * 2);
  };

  // Prevents YouTube's own autoplay from independently navigating the
  // background HTML5 player to a different video than the one ExoPlayer
  // is currently showing. Without this, if the background player buffers
  // slightly faster/slower than ExoPlayer and reaches its own end first,
  // YouTube's native autoplay could jump it to a different next-video than
  // the one advanceToNextVideo() (triggered by ExoPlayer's real state)
  // would pick — leaving the two players out of sync. All navigation is
  // meant to go through the native side's explicit trigger only.
  // kills youtube's own "up next" countdown so the web player never navigates by itself
  function cancelWebAutonav() {
    var cancel = document.querySelector('.ytp-autonav-endscreen-upnext-cancel-button, .ytp-autonav-endscreen-cancel-button');
    if (cancel) cancel.click();
  }

  function disableNativeAutoplay() {
    var video = document.querySelector('video');
    if (!video || video.__sparkyAutoplayGuarded) return;
    video.__sparkyAutoplayGuarded = true;
    video.addEventListener('ended', function () {
      // web copy just stops when it finishes, no loop and no autoplay.
      // only exoplayer ending moves to the next video (native side)
      video.__sparkyEnded = true;
      video.currentTime = 0;
      video.pause();
      cancelWebAutonav();
    });
    // the same <video> is reused for the next video, so the "finished" flag has to reset
    video.addEventListener('loadstart', function () { video.__sparkyEnded = false; });
    // Instant reaction to any attempt to un-mute -- the 500ms poll cycle
    // alone left a brief audible window right as an ad started (YouTube's
    // player sometimes resets muted=false internally when a new ad break
    // begins), which is the "ad plays and isn't muted" bug this closes.
    video.addEventListener('volumechange', function () {
      if (!video.muted && !webSound()) video.muted = true;
    });
  }

  function isWatchPage() {
    return window.location.pathname.indexOf('/watch') === 0;
  }

  /**
   * Fast-path stream extraction: YouTube's own page already fetched and
   * parsed ytInitialPlayerResponse (or ytplayer.config on some mobile page
   * variants) into memory before this script even runs. Reading it out
   * directly is a same-thread object lookup -- no network round-trip, no
   * HTML parse -- versus StreamExtractor.kt's NewPipe path, which re-fetches
   * and re-parses the whole watch page from scratch on the native side.
   *
   * Only handles the common case: a signed, ready-to-use progressive or
   * adaptive URL already present in streamingData. Some videos serve
   * cipher-scrambled URLs (needing YouTube's player.js signature/n-param
   * transform to decode) instead of a plain "url" field -- those are
   * deliberately left alone here (no attempt to reimplement YouTube's
   * cipher) and just fall through to null, which tells the Kotlin side to
   * fall back to NewPipeExtractor as usual. So this speeds up the common
   * case without touching the fallback path's correctness.
   */
  function __sparkyGetFastStreamData(videoId) {
    try {
      var data = window.ytInitialPlayerResponse ||
        (window.ytplayer && window.ytplayer.config && window.ytplayer.config.args &&
          JSON.parse(window.ytplayer.config.args.player_response || 'null'));
      if (!data || !data.streamingData) return null;

      // Make sure the player data actually matches the video we're being
      // asked about -- ytInitialPlayerResponse can lag behind window.location
      // by a beat during a fast SPA nav between two /watch pages.
      var responseVideoId = data.videoDetails && data.videoDetails.videoId;
      if (responseVideoId && responseVideoId !== videoId) return null;

      var streamingData = data.streamingData;
      var formats = (streamingData.formats || []).concat(streamingData.adaptiveFormats || []);

      // Only plain signed URLs count as "fast" -- cipher-scrambled streams
      // carry `signatureCipher`/`cipher` instead of `url` and need
      // YouTube's obfuscated player.js transform to decode, which this
      // fast path intentionally does not attempt.
      var usable = formats.filter(function (f) { return !!f.url; });
      if (usable.length === 0) return null;

      var progressive = usable.filter(function (f) {
        return f.mimeType && f.mimeType.indexOf('video/') === 0 && f.audioQuality;
      });
      var adaptiveVideo = usable.filter(function (f) {
        return f.mimeType && f.mimeType.indexOf('video/') === 0 && !f.audioQuality;
      });
      var adaptiveAudio = usable.filter(function (f) {
        return f.mimeType && f.mimeType.indexOf('audio/') === 0;
      });

      function toQuality(f, audioUrl) {
        return {
          label: (f.qualityLabel || (f.height ? f.height + 'p' : 'audio')),
          url: f.url,
          resolutionValue: f.height || 0,
          audioUrl: audioUrl || null
        };
      }

      var bestAudio = adaptiveAudio.sort(function (a, b) { return (b.bitrate || 0) - (a.bitrate || 0); })[0];
      var qualities = progressive.map(function (f) { return toQuality(f, null); })
        .concat(adaptiveVideo.map(function (f) { return toQuality(f, bestAudio ? bestAudio.url : null); }));

      if (qualities.length === 0) return null;

      return JSON.stringify({
        title: (data.videoDetails && data.videoDetails.title) || document.title.replace(' - YouTube', ''),
        durationSeconds: (data.videoDetails && parseInt(data.videoDetails.lengthSeconds, 10)) || 0,
        qualities: qualities
      });
    } catch (e) {
      return null;
    }
  }
  window.__sparkyGetFastStreamData = __sparkyGetFastStreamData;

  function reportVideoState() {
    var video = document.querySelector('video');
    if (!video) return;

    // Only mute on /watch pages -- that's the only place ExoPlayer's
    // overlay provides the actual audio the user hears, with this
    // background WebView player existing purely for watch-history
    // tracking. Shorts (/shorts/...) deliberately have no ExoPlayer
    // takeover (see extractVideoId's doc comment in MainActivity.kt), so
    // the WebView's own video element IS the real, user-facing playback
    // there and must stay audible.
    if (isWatchPage()) {
      if (!webSound()) {
        enforceAlwaysMuted(video);
        restoreVideoIfAdGone(video);
        disableNativeAutoplay();
        keepWebVideoPlaying(video);
      }
    } else if (window.location.pathname.indexOf('/shorts') !== 0) {
      // feed / search / channel previews autoplay a muted clip, nobody asked for it (data + battery)
      try {
        document.querySelectorAll('video').forEach(function (v) {
          if (!v.paused) v.pause();
          v.muted = true;
        });
      } catch (e) { /* ignore */ }
    }

    if (window.SparkyBridge && video.src) {
      var payload = {
        type: 'videoState',
        src: video.currentSrc || video.src,
        paused: video.paused,
        duration: video.duration || 0,
        currentTime: video.currentTime || 0,
        title: document.title.replace(' - YouTube', ''),
        adShowing: isAdShowing()
      };
      try {
        window.SparkyBridge.onVideoState(JSON.stringify(payload));
      } catch (e) { /* bridge not ready yet, ignore */ }
    }
  }

  // Continuous loop -- cheap checks, runs 24/7 while the WebView is alive.
  setInterval(function () {
    injectCssOnce();
    tryAdBackstop();
    reportVideoState();
    hideSponsoredCards();
    snapshotMixPanelIfPresent();
  }, 500);

  // React fast to DOM changes (YouTube is a SPA, url/content swap without reload)
  var observer = new MutationObserver(function () {
    injectCssOnce();
  });
  observer.observe(document.documentElement, { childList: true, subtree: true });

  injectCssOnce();
})();
