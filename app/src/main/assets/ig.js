// Runs inside an instagram.com page. Returns only the media the user asked for.
var IG = (function () {
  var HEADERS = { 'X-IG-App-ID': '936619743392459', 'X-ASBD-ID': '359341', 'X-IG-WWW-Claim': '0' };

  // Long numeric ids lose precision in JSON.parse, so quote them first.
  function parse(text) {
    return JSON.parse(text.replace(/"(pk|id)":\s*(\d{12,})/g, '"$1":"$2"'));
  }
  function bare(v) { return v == null ? '' : String(v).split('_')[0]; }

  function slim(m) {
    return {
      id: bare(m.pk || m.id),
      has_audio: m.has_audio === undefined ? null : m.has_audio,
      video_versions: m.video_versions || null,
      dash: m.video_dash_manifest || null,
      images: (m.image_versions2 && m.image_versions2.candidates) || null
    };
  }
  function product(p, user) {
    var u = p.user || p.owner || user || {};
    var kids = p.carousel_media && p.carousel_media.length ? p.carousel_media : [p];
    return { owner: u.username || '', isPrivate: u.is_private === true, media: kids.map(slim) };
  }
  function hasMedia(o) {
    return !!(o.video_versions || o.carousel_media || (o.image_versions2 && o.image_versions2.candidates));
  }
  function find(node, code, pk, depth) {
    if (!node || typeof node !== 'object' || depth > 60) return null;
    if (!Array.isArray(node) && hasMedia(node) &&
        (node.code === code || bare(node.pk) === pk || bare(node.id) === pk)) return node;
    for (var k in node) {
      var hit = find(node[k], code, pk, depth + 1);
      if (hit) return hit;
    }
    return null;
  }

  function scan(code, pk) {
    var path = location.pathname;
    if (path.indexOf('/accounts/login') === 0) return { state: 'login' };
    var tags = document.querySelectorAll('script[type="application/json"]');
    for (var i = 0; i < tags.length; i++) {
      var t = tags[i].textContent || '';
      if (t.indexOf('image_versions2') < 0 && t.indexOf('video_versions') < 0) continue;
      try {
        var hit = find(parse(t), code, pk, 0);
        if (hit) return { state: 'ok', data: product(hit) };
      } catch (e) {}
    }
    return { state: 'wait', ready: document.readyState, path: path };
  }

  function get(url) {
    return fetch(url, { headers: HEADERS, credentials: 'include' }).then(function (r) {
      if (/\/accounts\/login/.test(r.url) || r.status === 401) throw { code: 'login' };
      if (r.status === 429) throw { code: 'limit' };
      if (r.status === 404) throw { code: 'gone' };
      return r.text().then(function (t) {
        try { return parse(t); } catch (e) { throw { code: 'http', info: r.status }; }
      });
    });
  }
  function run(promise) {
    window.__igdl = { state: 'wait' };
    promise.then(function (d) { window.__igdl = { state: 'ok', data: d }; })
      .catch(function (e) {
        window.__igdl = { state: 'error', code: (e && e.code) || 'js', info: String((e && (e.info || e.message)) || '') };
      });
  }

  function post(pk) {
    run(get('/api/v1/media/' + pk + '/info/').then(function (j) {
      if (!j.items || !j.items.length) throw { code: 'gone' };
      return product(j.items[0]);
    }));
  }
  function userId(name) {
    return get('/api/v1/users/web_profile_info/?username=' + encodeURIComponent(name)).then(function (j) {
      var id = j.data && j.data.user && j.data.user.id;
      if (!id) throw { code: 'gone' };
      return id;
    });
  }
  function story(user, storyId, highlightId) {
    var key = highlightId ? Promise.resolve('highlight:' + highlightId) : userId(user);
    run(key.then(function (k) {
      return get('/api/v1/feed/reels_media/?reel_ids=' + encodeURIComponent(k)).then(function (j) {
        var reel = (j.reels && j.reels[k]) || (j.reels_media && j.reels_media[0]);
        var items = (reel && reel.items) || [];
        if (storyId) items = items.filter(function (it) { return bare(it.pk || it.id) === storyId; });
        if (!items.length) throw { code: 'gone' };
        var out = { owner: '', isPrivate: false, media: [] };
        items.forEach(function (it) {
          var p = product(it, reel.user);
          out.owner = out.owner || p.owner || (reel.user && reel.user.username) || '';
          out.isPrivate = out.isPrivate || p.isPrivate || (reel.user && reel.user.is_private === true);
          out.media = out.media.concat(p.media);
        });
        return out;
      });
    }));
  }
  return { scan: scan, post: post, story: story };
})();
if (typeof module !== 'undefined') module.exports = IG;
