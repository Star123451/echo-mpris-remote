(() => {
  if (!("mediaSession" in navigator) || window.echoMusicRemoteNavidrome) return;
  window.echoMusicRemoteNavidrome = true;

  const session = navigator.mediaSession;
  const maxCover = 8 * 1024 * 1024;
  const cache = new Map();
  let current;
  let lastPositionUpdate = 0;
  let pendingCover;
  let coverRetriedAt = 0;
  let pausedSeek;

  function readTrack() {
    const panel = document.querySelector(".music-player-panel");
    const title = panel?.querySelector(".songTitle")?.textContent.trim();
    if (!title) return;
    const audio = Array.from(document.querySelectorAll("audio"))
      .filter(media => media.currentSrc && (media.readyState > 0 || !media.paused))
      .sort((a, b) => Number(a.paused) - Number(b.paused))[0];
    if (!audio) return;
    const artist = panel.querySelector(".songArtist")?.textContent.trim() || "";
    const album = panel.querySelector(".songAlbum")?.textContent.trim() || "";
    const image = panel.querySelector(".img-content");
    const cover = image?.style.backgroundImage.match(/^url\(["']?(.*?)["']?\)$/)?.[1] || "";
    return { audio, title, artist, album, cover, key: JSON.stringify([audio.currentSrc, title, artist, album]) };
  }

  function publishMetadata(track, artwork) {
    const m = session.metadata;
    if (m?.title === track.title && m.artist === track.artist && m.album === track.album &&
        (m.artwork[0]?.src || "") === (artwork || "")) return;
    session.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist,
      album: track.album,
      artwork: artwork ? [{src: artwork, type: "image/jpeg"}] : []
    });
  }

  async function artworkData(src, signal) {
    const url = new URL(src, location.href);
    if (!["data:", "blob:", "http:", "https:"].includes(url.protocol)) return;
    const response = await fetch(url, { credentials: "same-origin", signal });
    if (!response.ok || Number(response.headers.get("Content-Length")) > maxCover) return;
    const stream = response.body?.getReader();
    if (!stream) return;
    const parts = [];
    let length = 0;
    try {
      while (true) {
        const { done, value } = await stream.read();
        if (done) break;
        length += value.byteLength;
        if (length > maxCover) {
          await stream.cancel();
          return;
        }
        parts.push(value);
      }
    } finally {
      stream.releaseLock();
    }
    const bitmap = await createImageBitmap(new Blob(parts));
    try {
      if (bitmap.width > 8192 || bitmap.height > 8192 || bitmap.width * bitmap.height > 24_000_000) return;
      const scale = Math.min(1, 512 / Math.max(bitmap.width, bitmap.height));
      const canvas = document.createElement("canvas");
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      const ctx = canvas.getContext("2d");
      ctx.fillStyle = "#121318";
      ctx.fillRect(0, 0, canvas.width, canvas.height);
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      return canvas.toDataURL("image/jpeg", 0.88);
    } finally {
      bitmap.close();
    }
  }

  function bindActions() {
    session.setActionHandler("play", () => {
      pausedSeek = undefined;
      readTrack()?.audio.play().catch(() => {});
    });
    session.setActionHandler("pause", () => readTrack()?.audio.pause());
    session.setActionHandler("seekto", ({ seekTime }) => {
      const audio = readTrack()?.audio;
      if (audio && Number.isFinite(seekTime) && Number.isFinite(audio.duration) && audio.duration > 0) {
        if (audio.paused) {
          pausedSeek = {audio, src: audio.currentSrc, until: performance.now() + 5000};
        }
        audio.currentTime = Math.max(0, Math.min(seekTime, audio.duration - 0.001));
        update(true);
      }
    });
    for (const [action, selector] of [["previoustrack", ".prev-audio"], ["nexttrack", ".next-audio"]]) {
      const click = () => {
        pausedSeek = undefined;
        document.querySelector(`.music-player-panel ${selector}`)?.click();
      };
      session.setActionHandler(action, document.querySelector(`.music-player-panel ${selector}`) ? click : null);
    }
  }

  function update(forcePosition = false) {
    const track = readTrack();
    if (!track) return;
    const now = performance.now();
    const changed = !current || track.key !== current.key || track.cover !== current.cover;
    if (changed) {
      pendingCover?.abort();
      pendingCover = undefined;
      coverRetriedAt = 0;
      current = track;
      bindActions();
    }

    const art = cache.get(track.cover);
    publishMetadata(track, art);
    if (!art && track.cover && !pendingCover && now >= coverRetriedAt) {
      const request = new AbortController();
      pendingCover = request;
      coverRetriedAt = now + 8000;
      artworkData(track.cover, AbortSignal.any([request.signal, AbortSignal.timeout(4500)]))
        .then(data => {
          if (!data || request.signal.aborted || current?.key !== track.key || current.cover !== track.cover) return;
          if (cache.size >= 6) cache.delete(cache.keys().next().value);
          cache.set(track.cover, data);
          publishMetadata(track, data);
        })
        .catch(() => {})
        .finally(() => { if (pendingCover === request) pendingCover = undefined; });
    }

    const { audio } = track;
    const playing = !audio.paused && !audio.ended;
    if (session.playbackState !== (playing ? "playing" : "paused")) {
      session.playbackState = playing ? "playing" : "paused";
    }
    if (changed || forcePosition || now - lastPositionUpdate >= 750) {
      lastPositionUpdate = now;
      if (Number.isFinite(audio.duration) && audio.duration > 0) {
        const position = Number.isFinite(audio.currentTime) ? audio.currentTime : 0;
        const playbackRate = Number.isFinite(audio.playbackRate) && audio.playbackRate > 0 ? audio.playbackRate : 1;
        session.setPositionState({
          duration: audio.duration,
          position: Math.max(0, Math.min(position, audio.duration)),
          playbackRate
        });
      } else {
        session.setPositionState();
      }
    }
  }

  // Navidrome's canplay handler can start a freshly buffered range after a seek.
  document.addEventListener("play", event => {
    const pending = pausedSeek;
    if (pending?.audio === event.target && pending.src === pending.audio.currentSrc &&
        performance.now() < pending.until) {
      pending.audio.pause();
    }
  }, true);
  document.addEventListener("pointerdown", event => {
    if (event.isTrusted && event.target.closest?.(".music-player-panel")) pausedSeek = undefined;
  }, true);
  document.addEventListener("keydown", event => {
    if (event.isTrusted && ["Space", "MediaPlayPause"].includes(event.code)) pausedSeek = undefined;
  }, true);
  for (const event of ["play", "pause", "loadedmetadata", "durationchange", "timeupdate", "seeked", "ratechange", "ended"]) {
    document.addEventListener(event, () => update(event !== "timeupdate"), true);
  }
  setInterval(() => update(), 1200);
  update();
})();
