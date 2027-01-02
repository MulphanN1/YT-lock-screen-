package com.ytbg.app

object Scripts {

    fun page(adBlock: Boolean, ambient: Boolean, noFeedPreview: Boolean = true): String =
        feedPreview(noFeedPreview) + PAGE + (if (adBlock) AD_BLOCK else "") + (if (ambient) AMBIENT else "")

    /** Tells the page whether anyone can see it: ambient glow and CSS animations pause while hidden. */
    fun visible(visible: Boolean): String =
        "window.__ytbgVisible=$visible;" +
            "if(window.__ytbgBg)window.__ytbgBg(${!visible});" +
            "if(window.__ytbgSetVisible)window.__ytbgSetVisible($visible);"

    /** Pauses YouTube's muted autoplay previews in the feed (they eat bandwidth meant for thumbnails). */
    fun feedPreview(block: Boolean): String = "window.__ytbgNoFeedPreview=$block;"

    /** Lightweight perf counters collected by the page script, as a single line. */
    const val PERF = "(window.__ytbgPerf ? window.__ytbgPerf() : 'no-script')"

    /** Ambient glow intensity, 0..1. */
    fun ambientStrength(strength: Float): String = "window.__ytbgAmbientStrength=$strength;"

    /** Enables or disables automatic stall / network-drop recovery on the page. */
    fun networkRecovery(enabled: Boolean): String = "window.__ytbgNetRecovery=$enabled;"

    /** Applies advanced runtime tuning (stall timeout and ambient tick interval). */
    fun advancedTuning(stallTimeoutMs: Long, ambientIntervalMs: Int): String =
        "window.__ytbgStallMs=$stallTimeoutMs;window.__ytbgAmbientMs=$ambientIntervalMs;" +
            "if(window.__ytbgRestartAmbient)window.__ytbgRestartAmbient();"

    /**
     * Injected into every page at document start. Makes the page believe it is always
     * visible (so YouTube does not pause itself) and reports play/pause state to Android.
     */
    private const val PAGE = """
(function () {
  if (window.__ytbg) return;
  window.__ytbg = true;

  function define(name, value) {
    try {
      Object.defineProperty(document, name, { get: function () { return value; }, configurable: true });
    } catch (e) {}
  }
  define('hidden', false);
  define('webkitHidden', false);
  define('visibilityState', 'visible');
  define('webkitVisibilityState', 'visible');
  try { document.hasFocus = function () { return true; }; } catch (e) {}

  // Only page-level events: element blur/focus must keep working for the search box.
  var stop = function (e) {
    if (e.target === window || e.target === document) e.stopImmediatePropagation();
  };
  ['visibilitychange', 'webkitvisibilitychange', 'freeze'].forEach(function (n) {
    document.addEventListener(n, stop, true);
    window.addEventListener(n, stop, true);
  });
  ['blur', 'pagehide'].forEach(function (n) { window.addEventListener(n, stop, true); });

  // Pause decorative CSS animations & transitions while screen is off / app is backgrounded.
  // The style exists only in the background: a permanent '.x *' rule costs a selector check
  // for every element on every style recalculation while the user scrolls.
  var BG_CSS = '*,*::before,*::after{animation:none!important;transition:none!important}';
  function setBg(bg) {
    if (!bg) { lagLast = Date.now(); lagVisible = true; }
    else lagVisible = false;
    var s = document.getElementById('ytbg-bg-style');
    if (bg) {
      if (s || !document.documentElement) return;
      s = document.createElement('style');
      s.id = 'ytbg-bg-style';
      s.textContent = BG_CSS;
      (document.head || document.documentElement).appendChild(s);
    } else if (s) {
      s.remove();
    }
  }
  window.__ytbgBg = setBg;
  if (window.__ytbgVisible === false) {
    if (document.documentElement) setBg(true);
    else document.addEventListener('DOMContentLoaded', function () { setBg(window.__ytbgVisible === false); });
  }

  function isPlayerPage() {
    var p = location.pathname;
    return p.indexOf('/watch') === 0 || p.indexOf('/shorts/') === 0 ||
      p.indexOf('/live/') === 0 || p.indexOf('/embed/') === 0;
  }
  // A muted video on the home/search/channel page is YouTube's inline preview, not our music.
  function isFeedPreview(v) {
    return !!v && v.muted && !isPlayerPage() && !userMuted;
  }
  window.__ytbgIsPreview = function () { return isFeedPreview(getVideo()); };

  // Perf counters for Settings → Crash log: thumbnail timings, protocol and main-thread lag.
  var imgN = 0, imgSum = 0, imgMax = 0, imgSlow = 0, imgH3 = 0, lagMax = 0, lagLast = Date.now();
  var lagVisible = window.__ytbgVisible !== false;
  var unmuteCalls = 0, previewPauses = 0;
  window.__ytbgResetLag = function () { lagLast = Date.now(); lagVisible = true; };
  try {
    var po = new PerformanceObserver(function (list) {
      var es = list.getEntries();
      for (var i = 0; i < es.length; i++) {
        var r = es[i], n = r.name || '';
        if (n.indexOf('ytimg.com') === -1 && n.indexOf('ggpht.com') === -1) continue;
        var d = r.duration || 0;
        imgN++; imgSum += d;
        if (d > imgMax) imgMax = d;
        if (d > 1500) imgSlow++;
        var proto = r.nextHopProtocol || '';
        if (proto === 'h3' || proto.indexOf('quic') !== -1) imgH3++;
      }
    });
    try { po.observe({ type: 'resource', buffered: true }); } catch (e) { po.observe({ entryTypes: ['resource'] }); }
  } catch (e) {}
  setInterval(function () {
    var now = Date.now(), visible = window.__ytbgVisible !== false;
    var lag = now - lagLast - 2000;
    lagLast = now;
    if (!visible || !lagVisible) { lagVisible = visible; return; }
    if (lag > lagMax && lag <= 5000) lagMax = lag;
  }, 2000);
  window.__ytbgPerf = function () {
    var s = 'img n=' + imgN + ' avg=' + (imgN ? Math.round(imgSum / imgN) : 0) + 'ms max=' + Math.round(imgMax) +
      'ms slow=' + imgSlow + ' h3=' + imgH3 + ', lag=' + lagMax + 'ms, unmute=' + unmuteCalls +
      ', previews=' + previewPauses + ', imgErr=' + (window.__ytbgImgErr || 0);
    lagMax = 0;
    return s;
  };

  // Cached video id parser supporting /watch?v=, /shorts/<id>, /live/<id>, and /embed/<id>.
  var lastHref = '', lastId = '';
  function videoId() {
    var href = location.href;
    if (href === lastHref) return lastId;
    lastHref = href;
    var id = new URLSearchParams(location.search).get('v');
    if (!id) {
      var m = location.pathname.match(/^\/(?:shorts|live|embed)\/([A-Za-z0-9_-]{11})/);
      if (m) id = m[1];
    }
    lastId = id || '';
    return lastId;
  }

  var cachedVideo = null;
  function getVideo() {
    if (cachedVideo && cachedVideo.isConnected) return cachedVideo;
    cachedVideo = document.querySelector('video');
    return cachedVideo;
  }

  // Prefer the page's own Media Session data: it has the channel name and artwork.
  function state() {
    var v = getVideo();
    var md = navigator.mediaSession && navigator.mediaSession.metadata;
    var id = videoId();
    var title = (md && md.title) || (document.title || '').replace(/\s*-\s*YouTube( Music)?$/, '');
    var artist = (md && md.artist) || '';
    var art = '';
    if (md && md.artwork && md.artwork.length) art = md.artwork[md.artwork.length - 1].src;
    if (!/^https?:/.test(art)) art = id ? 'https://i.ytimg.com/vi/' + id + '/mqdefault.jpg' : '';
    return [
      !!(v && !v.paused && !v.ended),
      title,
      artist,
      art,
      v ? Math.floor(v.currentTime * 1000) : 0,
      v && isFinite(v.duration) ? Math.floor(v.duration * 1000) : 0,
      id
    ];
  }
  window.__ytbgState = state;

  var lastReportKey = '', lastReportAt = 0;
  function report(force) {
    try {
      var v = getVideo();
      if (!window.YTBG || !v) return;
      // Feed previews must not start the player notification or grab audio focus.
      if (isFeedPreview(v)) return;
      var s = state();
      var now = Date.now();
      var key = s[0] + '|' + s[1] + '|' + s[2] + '|' + s[5] + '|' + s[6];
      if (!force && key === lastReportKey && !s[0] && now - lastReportAt < 10000) return;
      lastReportKey = key;
      lastReportAt = now;
      window.YTBG.onState(JSON.stringify(s));
    } catch (e) {}
  }
  function reportEvent() { report(true); }
  ['play', 'playing', 'pause', 'ended', 'emptied', 'loadedmetadata', 'durationchange', 'seeked', 'ratechange']
    .forEach(function (n) { document.addEventListener(n, reportEvent, true); });
  // Periodic heartbeat; player events handle immediate state changes.
  setInterval(function () { report(false); }, 8000);

  // m.youtube.com often starts autoplay muted with a "Tap to unmute" overlay even when
  // WebView allows unmuted autoplay. Dismiss the overlay and unmute unless an ad is playing
  // or the user explicitly muted the player.
  var UNMUTE_SEL = '.ytp-unmute,.ytp-unmute-button,.ytp-muted-autoplay-button,.ytm-muted-autoplay-overlay button';
  var UNMUTE_TEXT = /^\s*(включить звук|нажмите,?\s*чтобы включить звук|unmute|tap to unmute)\s*$/i;
  var userMuted = false;
  var lastUnmuteVid = null;
  // Limited attempts per video: YouTube re-mutes some players, and an unlimited
  // volumechange -> unmute -> volumechange ping-pong would peg the page's main thread.
  var unmuteBudget = 0;
  var wasAdShowing = false;
  document.addEventListener('click', function (e) {
    if (!e.isTrusted) return;
    var t = e.target && e.target.closest && e.target.closest('.ytp-mute-button');
    if (t) {
      var v = getVideo();
      if (v) {
        userMuted = !v.muted;
        lastUnmuteVid = videoId();
      }
    }
    if (!userMuted) unmuteBudget = 8;
  }, true);
  document.addEventListener('touchend', function (e) {
    if (!e.isTrusted || userMuted) return;
    unmuteBudget = 8;
  }, { passive: true, capture: true });

  function isVisible(el) {
    if (!el || !el.isConnected) return false;
    var s = getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden' && s.opacity !== '0';
  }

  function findUnmuteButton(player) {
    var btn = document.querySelector(UNMUTE_SEL);
    if (btn && isVisible(btn)) return btn;
    if (!player) return null;
    var buttons = player.querySelectorAll('button');
    for (var i = 0; i < buttons.length; i++) {
      var b = buttons[i];
      var label = ((b.textContent || '') + ' ' + (b.getAttribute('aria-label') || '')).trim();
      if (label && UNMUTE_TEXT.test(label) && isVisible(b)) return b;
    }
    return null;
  }

  function unmute() {
    // Only the real watch/shorts/live/embed player: feed previews are muted on purpose.
    if (!isPlayerPage()) return;
    var v = getVideo();
    if (!v) return;
    var id = videoId();
    if (id !== lastUnmuteVid) {
      lastUnmuteVid = id;
      userMuted = false;
      wasAdShowing = false;
      unmuteBudget = 8;
    }
    // Fast path: already audible and no explicit unmute overlay present -> avoid forced layout.
    var quickBtn = document.querySelector(UNMUTE_SEL);
    if (!v.muted && v.volume > 0 && !quickBtn) return;

    var player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
    if (player && player.classList.contains('ad-showing')) {
      wasAdShowing = true;
      return;
    }
    if (wasAdShowing) {
      wasAdShowing = false;
      unmuteBudget = 8;
    }
    if (unmuteBudget <= 0) return;

    var quickVisible = !!(quickBtn && isVisible(quickBtn));
    if (userMuted && !quickVisible) return;
    var btn = quickVisible ? quickBtn : findUnmuteButton(player);
    if (!v.muted && v.volume > 0 && !btn) return;

    unmuteBudget--;
    unmuteCalls++;
    if (btn) {
      userMuted = false;
      try { btn.click(); } catch (e) {}
    }
    if (userMuted) return;
    if (!v.muted && v.volume > 0 && !(btn && isVisible(btn))) return;
    try {
      if (player && player.isMuted && player.isMuted() && player.unMute) player.unMute();
      if (player && player.getVolume && player.getVolume() === 0 && player.setVolume) player.setVolume(100);
    } catch (e) {}
    if (v.muted) v.muted = false;
    if (v.volume === 0) v.volume = 1;
    // If YouTube's overlay refused a synthetic click, hide it once audio is actually unmuted.
    if (btn && !v.muted && isVisible(btn)) {
      btn.style.display = 'none';
    }
  }

  var unmuteT1 = null, unmuteT2 = null;
  function scheduleUnmute() {
    unmute();
    if (unmuteT1) clearTimeout(unmuteT1);
    if (unmuteT2) clearTimeout(unmuteT2);
    unmuteT1 = setTimeout(unmute, 250);
    unmuteT2 = setTimeout(unmute, 800);
  }
  ['play', 'playing', 'loadedmetadata', 'canplay']
    .forEach(function (n) { document.addEventListener(n, scheduleUnmute, true); });
  document.addEventListener('volumechange', unmute, true);

  // Feed autoplay previews download video in parallel with the thumbnails: stop them.
  if (window.__ytbgNoFeedPreview === undefined) window.__ytbgNoFeedPreview = true;
  document.addEventListener('playing', function (e) {
    var v = e.target;
    if (!(v instanceof HTMLVideoElement) || !window.__ytbgNoFeedPreview) return;
    if (!isFeedPreview(v)) return;
    previewPauses++;
    try { v.pause(); } catch (err) {}
  }, true);

  // "Video paused. Continue watching?": keep YouTube's idle clock fresh and confirm dialog if paused.
  var CONFIRM = /^\s*(да|продолжить|продолжить просмотр|yes|continue|continue watching)\s*[.!]?\s*$/i;
  setInterval(function () { window._lact = Date.now(); }, 25000);
  setInterval(function () {
    var v = getVideo();
    if (!v || !v.paused || v.ended) return;
    var dialogs = document.querySelectorAll(
      'yt-confirm-dialog-renderer,ytm-confirm-dialog-renderer,tp-yt-paper-dialog,ytm-dialog,[role="dialog"]');
    for (var i = 0; i < dialogs.length; i++) {
      var buttons = dialogs[i].querySelectorAll('button,yt-button-renderer,ytm-button-renderer,a');
      for (var j = 0; j < buttons.length; j++) {
        if (CONFIRM.test(buttons[j].textContent || buttons[j].getAttribute('aria-label') || '')) {
          buttons[j].click();
          if (v.paused && !v.ended) v.play();
          return;
        }
      }
    }
  }, 10000);

  // Retry failed YouTube thumbnails once (helps recover blank gray cards after transient network drops).
  window.__ytbgImgErr = 0;
  document.addEventListener('error', function (e) {
    var img = e.target;
    if (!(img instanceof HTMLImageElement)) return;
    var src = img.currentSrc || img.getAttribute('src') || '';
    if (!src || (src.indexOf('ytimg.com') === -1 && src.indexOf('ggpht.com') === -1)) return;
    if (img.dataset.ytbgRetry === src) return;
    window.__ytbgImgErr++;
    img.dataset.ytbgRetry = src;
    setTimeout(function () {
      if (!img.isConnected || img.naturalWidth > 0) return;
      var orig = img.getAttribute('src') || src;
      img.removeAttribute('src');
      img.src = orig;
    }, 1200);
  }, true);

  // SponsorBlock: Android fills __ytbgSegments with [start, end] pairs for the video.
  window.__ytbgSegments = { id: '', list: [] };
  document.addEventListener('timeupdate', function (e) {
    var s = window.__ytbgSegments;
    if (!s.list.length) return;
    var v = e.target;
    if (!(v instanceof HTMLVideoElement)) return;
    if (videoId() !== s.id) return;
    var t = v.currentTime;
    for (var i = 0; i < s.list.length; i++) {
      if (t >= s.list[i][0] && t < s.list[i][1] - 0.5) { v.currentTime = s.list[i][1]; return; }
    }
  }, true);

  // Network Watchdog: recovers playback stalled after tunnels, metro or weak signal.
  if (window.__ytbgNetRecovery === undefined) window.__ytbgNetRecovery = true;
  window.__ytbgUserPaused = false;
  var lastUserClickAt = 0;
  document.addEventListener('click', function (e) {
    if (e.isTrusted) lastUserClickAt = Date.now();
  }, true);

  var stallTimer = null, stallRetries = 0, stallTime = 0, netCheckTimer = null;
  function clearStall() {
    if (stallTimer) { clearTimeout(stallTimer); stallTimer = null; }
  }
  function notifyStalled(reason) {
    try {
      if (window.YTBG && window.YTBG.onPlaybackStalled) window.YTBG.onPlaybackStalled(reason || 'stalled');
    } catch (e) {}
  }
  function nudgeVideo(v) {
    try {
      var retry = document.querySelector('.ytp-error button,.ytp-offline-slate button,ytm-offline-slate button');
      if (retry && isVisible(retry)) retry.click();
    } catch (e) {}
    if (!v) return;
    try {
      if (!v.error && v.readyState >= 2 && isFinite(v.currentTime) && v.currentTime > 0.25) {
        v.currentTime = v.currentTime - 0.05;
      }
      var p = v.play && v.play();
      if (p && p.catch) p.catch(function () {});
      var player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
      if (player && player.playVideo) player.playVideo();
    } catch (e) {}
  }
  function scheduleStallCheck(v, delayMs) {
    clearStall();
    stallTime = v ? v.currentTime : 0;
    stallTimer = setTimeout(function () {
      stallTimer = null;
      if (!window.__ytbgNetRecovery || window.__ytbgUserPaused) return;
      var cur = getVideo();
      if (!cur || cur.ended) return;
      if (cur.paused && !cur.error) return;
      var player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
      if (player && player.classList.contains('ad-showing')) return;
      if (!cur.error && Math.abs(cur.currentTime - stallTime) > 0.25 && cur.readyState >= 3) {
        stallRetries = 0;
        return;
      }
      if (!cur.error && stallRetries === 0) {
        stallRetries = 1;
        nudgeVideo(cur);
        scheduleStallCheck(cur, 8500);
      } else {
        stallRetries = 0;
        notifyStalled(cur.error ? 'error' : 'stalled');
      }
    }, delayMs);
  }
  document.addEventListener('play', function (e) {
    if (!(e.target instanceof HTMLVideoElement)) return;
    window.__ytbgUserPaused = false;
    clearStall();
    stallRetries = 0;
  }, true);
  document.addEventListener('playing', function (e) {
    if (!(e.target instanceof HTMLVideoElement)) return;
    window.__ytbgUserPaused = false;
    clearStall();
    stallRetries = 0;
  }, true);
  document.addEventListener('pause', function (e) {
    if (!(e.target instanceof HTMLVideoElement)) return;
    clearStall();
    if (Date.now() - lastUserClickAt < 700) window.__ytbgUserPaused = true;
  }, true);
  document.addEventListener('ended', function (e) {
    if (!(e.target instanceof HTMLVideoElement)) return;
    clearStall();
    stallRetries = 0;
  }, true);
  ['waiting', 'stalled', 'error'].forEach(function (n) {
    document.addEventListener(n, function (e) {
      var v = e.target;
      if (!(v instanceof HTMLVideoElement)) return;
      if (!window.__ytbgNetRecovery || window.__ytbgUserPaused || v.ended) return;
      if (v.paused && n !== 'error') return;
      if (n === 'error') {
        stallRetries = 1;
        scheduleStallCheck(v, 2500);
      } else if (!stallTimer) {
        var waitMs = (typeof window.__ytbgStallMs === 'number' && window.__ytbgStallMs >= 3000) ? window.__ytbgStallMs : 9000;
        scheduleStallCheck(v, waitMs);
      }
    }, true);
  });

  window.__ytbgRecoverNetwork = function () {
    if (!window.__ytbgNetRecovery || window.__ytbgUserPaused) return;
    if (netCheckTimer) { clearTimeout(netCheckTimer); netCheckTimer = null; }
    var v = getVideo();
    if (!v) {
      if (videoId()) notifyStalled('no_video');
      return;
    }
    if (v.ended) return;
    var t0 = v.currentTime;
    nudgeVideo(v);
    netCheckTimer = setTimeout(function () {
      netCheckTimer = null;
      if (!window.__ytbgNetRecovery || window.__ytbgUserPaused) return;
      var cur = getVideo();
      if (!cur || cur.ended) return;
      if (cur.paused || cur.error || Math.abs(cur.currentTime - t0) < 0.25) {
        notifyStalled('network_return');
      }
    }, 4500);
  };
})();
"""

    /**
     * Strips ads from the player data YouTube downloads, hides ad banners and
     * fast-forwards (muted) through video ads that still get through.
     */
    private const val AD_BLOCK = """
(function () {
  if (window.__ytbgAds) return;
  window.__ytbgAds = true;

  function prune(o) {
    if (!o || typeof o !== 'object' || Array.isArray(o)) return o;
    if (o.adPlacements !== undefined) delete o.adPlacements;
    if (o.adSlots !== undefined) delete o.adSlots;
    if (o.playerAds !== undefined) delete o.playerAds;
    if (o.adBreakHeartbeatParams !== undefined) delete o.adBreakHeartbeatParams;
    if (o.playerResponse && typeof o.playerResponse === 'object' && !Array.isArray(o.playerResponse)) {
      prune(o.playerResponse);
    }
    return o;
  }
  // O(1) property checks on parsed objects instead of triple full-string indexOf() scans on MB payloads.
  var parse = JSON.parse;
  JSON.parse = function () {
    var res = parse.apply(this, arguments);
    if (!res || typeof res !== 'object') return res;
    if (Array.isArray(res)) {
      if (res.length <= 10) {
        for (var i = 0; i < res.length; i++) prune(res[i]);
      }
      return res;
    }
    return prune(res);
  };
  var json = Response.prototype.json;
  Response.prototype.json = function () { return json.apply(this, arguments).then(prune); };
  var initial;
  try {
    Object.defineProperty(window, 'ytInitialPlayerResponse', {
      configurable: true,
      get: function () { return initial; },
      set: function (v) { initial = prune(v); }
    });
  } catch (e) {}

  var css = 'ytm-promoted-sparkles-web-renderer,ytm-promoted-video-renderer,ytm-companion-ad-renderer,' +
    'ytm-ad-slot-renderer,ad-slot-renderer,ytm-display-ad-renderer,ytm-mealbar-promo-renderer,' +
    'ytm-statement-banner-renderer,ytm-brand-video-singleton-renderer,#player-ads,.video-ads,' +
    '.ytp-ad-module,.ytp-ad-overlay-container{display:none!important}';
  function addCss() {
    var style = document.createElement('style');
    style.textContent = css;
    (document.head || document.documentElement).appendChild(style);
  }
  if (document.documentElement) addCss(); else document.addEventListener('DOMContentLoaded', addCss);

  var saved = null, cachedPlayer = null, cachedVideo = null;
  function checkAd() {
    var nextDelay = 1500;
    try {
      if (!cachedPlayer || !cachedPlayer.isConnected) {
        cachedPlayer = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
      }
      if (!cachedVideo || !cachedVideo.isConnected) {
        cachedVideo = document.querySelector('video');
      }
      var player = cachedPlayer, v = cachedVideo;
      if (player && v) {
        if (player.classList.contains('ad-showing')) {
          nextDelay = 250;
          var skip = document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button');
          if (skip) skip.click();
          if (!saved) saved = { muted: v.muted, rate: v.playbackRate };
          v.muted = true;
          if (isFinite(v.duration) && v.duration > 0.2 && v.currentTime < v.duration - 0.2) {
            v.currentTime = v.duration - 0.05;
          }
          if (v.playbackRate !== 16) v.playbackRate = 16;
        } else if (saved) {
          v.muted = saved.muted;
          v.playbackRate = saved.rate;
          saved = null;
        } else if (v.paused) {
          nextDelay = 3000;
        }
      } else {
        nextDelay = 2500;
      }
    } catch (e) {}
    setTimeout(checkAd, nextDelay);
  }
  setTimeout(checkAd, 1000);
})();
"""

    /**
     * Ambient lighting: a blurred copy of the video glows above and below the player, like
     * YouTube's own "ambient mode" on desktop. The frame is drawn into a 16x9 canvas, which
     * scaled up and blurred costs next to nothing; a screen-blended overlay brightens the dark
     * page around the player without touching YouTube's own layout. The colours of the top third
     * (left, middle, right) go to Android for the app header. Dark theme only, only while visible.
     */
    private const val AMBIENT = """
(function () {
  if (window.__ytbgAmbient) return;
  window.__ytbgAmbient = true;
  if (window.__ytbgVisible === undefined) window.__ytbgVisible = true;

  var W = 16, H = 9, BELOW = 200;
  var box = null, ctx = null, shown = false, lastTime = -1, lastMask = '';
  var dark = false, darkCheckedAt = 0, sent = null;
  var boundsDirty = true, boundsCheckedAt = 0, lastRectValid = false;
  var boundsTimer = null, interactingUntil = 0;

  function create() {
    box = document.createElement('div');
    box.style.cssText = 'display:none;position:fixed;left:0;top:0;width:100%;height:0;pointer-events:none;' +
      'z-index:2147483000;mix-blend-mode:screen;opacity:0;transition:opacity .6s;overflow:hidden;' +
      'contain:strict';
    var canvas = document.createElement('canvas');
    canvas.width = W;
    canvas.height = H;
    canvas.style.cssText = 'display:block;width:100%;height:100%;filter:blur(24px) saturate(1.5);transform:scale(1.25)';
    box.appendChild(canvas);
    document.documentElement.appendChild(box);
    // GPU canvas: the video frame is scaled to 16x9 on the GPU and only 48 pixels are read back.
    // willReadFrequently would force a CPU canvas and copy every full video frame to RAM.
    ctx = canvas.getContext('2d');
  }

  function markBoundsDirty() {
    boundsDirty = true;
    if (!shown || !window.__ytbgVisible || boundsTimer) return;
    boundsTimer = setTimeout(function () {
      boundsTimer = null;
      if (!shown || !window.__ytbgVisible) return;
      updateBounds(document.querySelector('.html5-video-player video') || document.querySelector('video'));
    }, 120);
  }
  function markInteracting() {
    interactingUntil = Date.now() + 500;
  }
  window.addEventListener('touchstart', markInteracting, { passive: true, capture: true });
  window.addEventListener('scroll', function () {
    markInteracting();
    markBoundsDirty();
  }, { passive: true, capture: true });
  window.addEventListener('resize', markBoundsDirty, { passive: true });
  try {
    var mq = matchMedia('(prefers-color-scheme: dark)');
    if (mq.addEventListener) mq.addEventListener('change', function () { darkCheckedAt = 0; });
  } catch (e) {}

  function pageIsDark() {
    var els = [document.querySelector('ytm-app'), document.body, document.documentElement];
    for (var i = 0; i < els.length; i++) {
      if (!els[i]) continue;
      var c = (getComputedStyle(els[i]).backgroundColor.match(/[\d.]+/g) || []).map(Number);
      if (c.length < 3 || (c.length > 3 && c[3] === 0)) continue;
      return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2] < 90;
    }
    return matchMedia('(prefers-color-scheme: dark)').matches;
  }

  function strength() {
    var s = window.__ytbgAmbientStrength;
    return typeof s === 'number' ? s : 0.55;
  }

  /** rgb: [r, g, b] for the left, middle and right of the top of the frame, or null. */
  function send(rgb) {
    if (sent === rgb) return;
    if (rgb && sent && rgb.every(function (x, i) { return Math.abs(x - sent[i]) < 8; })) return;
    sent = rgb;
    var hex = function (x) { return (256 | x).toString(16).slice(1); };
    var text = '';
    if (rgb) {
      for (var i = 0; i < rgb.length; i += 3) {
        text += (i ? ',' : '') + '#' + hex(rgb[i]) + hex(rgb[i + 1]) + hex(rgb[i + 2]);
      }
    }
    try { if (window.YTBG) window.YTBG.onAmbient(text); } catch (e) {}
  }

  function hide() {
    if (boundsTimer) { clearTimeout(boundsTimer); boundsTimer = null; }
    if (box && (shown || box.style.display !== 'none')) {
      box.style.opacity = '0';
      box.style.display = 'none';
      box.style.willChange = 'auto';
      shown = false;
    }
    lastTime = -1;
    lastRectValid = false;
    boundsDirty = true;
    send(null);
  }

  function updateBounds(v) {
    if (!v || !box) return false;
    var r = (v.closest('.html5-video-player') || v).getBoundingClientRect();
    boundsDirty = false;
    boundsCheckedAt = Date.now();
    if (r.bottom <= 0 || r.height < 50) {
      lastRectValid = false;
      hide();
      return false;
    }
    lastRectValid = true;
    // Glow everywhere above the player, then fading out below it; never over the video.
    var top = Math.max(0, Math.round(r.top)), bottom = Math.round(r.bottom);
    var mask = 'linear-gradient(to bottom,#000 0,#000 ' + top + 'px,transparent ' + top + 'px,transparent ' +
      bottom + 'px,#000 ' + bottom + 'px,transparent ' + (bottom + BELOW) + 'px)';
    if (mask !== lastMask) {
      lastMask = mask;
      box.style.height = (bottom + BELOW) + 'px';
      box.style.webkitMaskImage = mask;
      box.style.maskImage = mask;
    }
    return true;
  }

  var timer = null;
  function tick() {
    if (!window.__ytbgVisible) return;
    var now = Date.now();
    if (now < interactingUntil) return;
    if (location.pathname.indexOf('/watch') !== 0 || document.fullscreenElement) return hide();
    var v = document.querySelector('.html5-video-player video') || document.querySelector('video');
    if (!v || v.readyState < 3 || !v.videoWidth) return hide();
    if (now - darkCheckedAt > 5000) { dark = pageIsDark(); darkCheckedAt = now; }
    if (!dark) return hide();
    if (!box) create();
    if (boundsDirty || !lastRectValid || now - boundsCheckedAt > 2000) {
      if (!updateBounds(v)) return;
    }

    if (!v.paused && v.currentTime !== lastTime) {
      lastTime = v.currentTime;
      // Blend into the previous frames so the light drifts instead of flickering.
      ctx.globalAlpha = shown ? 0.35 : 1;
      try { ctx.drawImage(v, 0, 0, W, H); } catch (e) { return; }
      try {
        // The top third of the frame, averaged in three columns: what the glow shows up there.
        var rows = 3, d = ctx.getImageData(0, 0, W, rows).data, sum = [0, 0, 0, 0, 0, 0, 0, 0, 0], n = [0, 0, 0];
        for (var y = 0; y < rows; y++) {
          for (var x = 0; x < W; x++) {
            var p = (y * W + x) * 4, col = Math.min(2, Math.floor(x * 3 / W));
            sum[col * 3] += d[p]; sum[col * 3 + 1] += d[p + 1]; sum[col * 3 + 2] += d[p + 2]; n[col]++;
          }
        }
        send(sum.map(function (val, i) { return Math.round(val / n[Math.floor(i / 3)]); }));
      } catch (e) {}
    }
    var opacity = String(strength());
    if (!shown || box.style.display !== 'block' || box.style.opacity !== opacity) {
      box.style.display = 'block';
      box.style.willChange = 'opacity';
      box.style.opacity = opacity;
      shown = true;
    }
  }

  function ambientDelay() {
    var ms = window.__ytbgAmbientMs;
    return (typeof ms === 'number' && ms >= 300) ? ms : 900;
  }
  function startAmbientTimer() {
    if (timer) clearInterval(timer);
    timer = setInterval(tick, ambientDelay());
  }
  window.__ytbgRestartAmbient = function () {
    if (window.__ytbgVisible && timer) startAmbientTimer();
  };
  window.__ytbgSetVisible = function (visible) {
    if (visible) {
      if (window.__ytbgResetLag) window.__ytbgResetLag();
      boundsDirty = true;
      if (!timer) startAmbientTimer();
    } else {
      if (timer) { clearInterval(timer); timer = null; }
      hide();
    }
  };
  if (window.__ytbgVisible) startAmbientTimer();
})();
"""

    /** Player "next" button, else the next playlist item, else the first recommended video. */
    const val NEXT = """
(function () {
  var button = document.querySelector('.ytp-next-button:not([aria-disabled="true"])');
  if (button) { button.click(); return; }
  var params = new URLSearchParams(location.search);
  var id = params.get('v');
  var list = params.get('list');
  var links = document.querySelectorAll('a[href*="/watch?v="]');
  if (list) {
    var afterCurrent = false;
    for (var i = 0; i < links.length; i++) {
      var p = new URL(links[i].href).searchParams;
      if (p.get('list') !== list) continue;
      if (p.get('v') === id) { afterCurrent = true; continue; }
      if (afterCurrent) { links[i].click(); return; }
    }
  }
  for (var j = 0; j < links.length; j++) {
    var v = new URL(links[j].href).searchParams.get('v');
    if (v && v !== id) { links[j].click(); return; }
  }
})();
"""

    /** Restart the track if it has been playing for a while, otherwise go to previous / back. */
    const val PREVIOUS = """
(function () {
  var v = document.querySelector('video');
  if (v && v.currentTime > 5) { v.currentTime = 0; return; }
  var button = document.querySelector('.ytp-prev-button:not([aria-disabled="true"])');
  if (button) { button.click(); return; }
  history.back();
})();
"""

    const val PLAY =
        "(function(){window.__ytbgUserPaused=false;var v=document.querySelector('video');if(!v)return;var p=document.querySelector('.html5-video-player');if(!p||!p.classList.contains('ad-showing')){v.muted=false;if(v.volume===0)v.volume=1;}v.play();})();"

    const val PAUSE = "(function(){window.__ytbgUserPaused=true;var v=document.querySelector('video');if(v)v.pause();})();"

    const val RECOVER_NETWORK = "if(window.__ytbgRecoverNetwork)window.__ytbgRecoverNetwork();"

    /** Polled from Android as a fallback for the JavaScript interface. */
    const val STATE =
        "(window.__ytbgState && document.querySelector('video') && !(window.__ytbgIsPreview && window.__ytbgIsPreview()))" +
            " ? window.__ytbgState() : null"

    /** Lowest quality while nobody sees the video: less data and far less decoding work. */
    const val LOW_QUALITY = """
(function () {
  var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
  if (!p || !p.setPlaybackQualityRange) return;
  try {
    if (!window.__ytbgQuality) window.__ytbgQuality = (p.getPlaybackQuality && p.getPlaybackQuality()) || 'auto';
    p.setPlaybackQualityRange('tiny', 'tiny');
    if (p.setPlaybackQuality) p.setPlaybackQuality('tiny');
  } catch (e) {}
})();
"""

    const val RESTORE_QUALITY = """
(function () {
  var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
  var q = window.__ytbgQuality;
  window.__ytbgQuality = null;
  // A page reloaded in the background has no saved quality: go back to automatic.
  if (!q || q === 'unknown') q = 'auto';
  if (!p || !p.setPlaybackQualityRange) return;
  try {
    p.setPlaybackQualityRange(q, q);
    if (p.setPlaybackQuality) p.setPlaybackQuality(q);
  } catch (e) {}
})();
"""

    /** [videoId] must already be validated: it is pasted into the script. */
    fun segments(videoId: String, segments: List<Segment>): String {
        val list = segments.joinToString(",", "[", "]") { "[${it.first},${it.second}]" }
        return "window.__ytbgSegments={id:'$videoId',list:$list};"
    }

    fun seekTo(positionMs: Long): String =
        "(function(){var v=document.querySelector('video');if(v)v.currentTime=${positionMs / 1000.0};})();"
}
