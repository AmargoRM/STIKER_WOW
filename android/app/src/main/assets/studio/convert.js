// Conversión en el navegador: video, GIF o imagen + audio -> sticker WebP + audio Ogg/Opus (formato de WhatsApp).
// No depende de WhatsApp; usa <video>, ImageDecoder (GIF), canvas (WebP), WebAudio y WebCodecs.
(() => {
  const WAAS = (window.WAAS = window.WAAS || {});
  const log = (lvl, ev, data) => (WAAS.log ? WAAS.log(lvl, ev, data) : console.log(ev, data));

  const SIDE = 512;                    // max side (512 for static images; 224-384 for silky 30fps video)
  const MAX_STICKER_BYTES = 960_000;   // WhatsApp Audio Sticker limit is 1 MB (40 KB safety margin)
  const SAFE_BYTES = 890_000;          // Target estimation margin under 1 MB
  const MAX_AUDIO_BYTES = 1_000_000;
  const SAMPLE_RATE = 48000;
  const CAPTURE_MEM_BYTES = 260e6;     // RAM cap supporting 10s @ 30fps (300 frames @ 384px)
  const SIDES = [384, 320, 256, 224, 192, 160, 128, 96];
  const SAMPLE_SIDES = [384, 320, 256, 224, 192, 160, 128];
  const FPS_LIST = [30, 25, 20, 15, 12, 10, 8];
  const Q_MID = 0.32;
  const Q_MIN = 0.12;
  const Q_BY_SIDE = { 512: 0.72, 384: 0.65, 320: 0.60, 256: 0.56, 224: 0.54, 192: 0.52, 160: 0.50, 128: 0.46, 96: 0.44 };

  // Strongly prioritize smooth 30fps motion (no jitter!) while picking the crispest resolution + WebP quality.
  const FPS_SCORE = { 30: 160, 25: 140, 20: 112, 15: 72, 12: 46, 10: 28, 8: 14 };
  function score(side, fps, qEst = 0.5) {
    return (FPS_SCORE[fps] || 0) + (38 * side) / 384 + 18 * qEst - (side < 192 ? (192 - side) * 0.55 : 0);
  }

  // Always capture at 30fps for clips up to 10s so stickers play silky smooth (25-30fps).
  function captureFpsFor(dur) {
    return dur <= 10 ? 30 : dur <= 20 ? 25 : 20;
  }

  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const te = new TextEncoder();

  function checkAbort(signal) {
    if (signal && signal.aborted) throw new DOMException("Cancelled by user", "AbortError");
  }

  // ---------------------------------------------------------------- video
  function loadVideo(file) {
    return new Promise((resolve, reject) => {
      const v = document.createElement("video");
      v.muted = true;
      v.playsInline = true;
      v.preload = "auto";
      const url = URL.createObjectURL(file);
      const timer = setTimeout(() => { URL.revokeObjectURL(url); reject(new Error("Timed out loading video")); }, 30000);
      v.onloadeddata = async () => {
        clearTimeout(timer);
        // Algunos videos recortados conservan marcas de tiempo que no empiezan en 0
        // (p. ej. empiezan en 130 s). Chrome se posiciona en el primer cuadro: ese es el desfase.
        v._waasOffset = Number.isFinite(v.currentTime) ? v.currentTime : 0;
        if (v.readyState < 3) {
          await new Promise((r) => { const t = setTimeout(r, 1500); v.addEventListener("canplay", () => { clearTimeout(t); r(); }, { once: true }); });
        }
        // Only run end-seek duration recovery when the container omits duration (e.g., WebM Infinity)
        const initialDuration = v.duration;
        if (!Number.isFinite(v.duration) || v.duration <= 0) {
          const seekWait = (t) => new Promise((r) => {
            const to = setTimeout(r, 2500);
            v.addEventListener("seeked", () => { clearTimeout(to); r(); }, { once: true });
            v.currentTime = t;
          });
          await seekWait(1e7);
          await sleep(40);
          for (let i = 0; i < 4 && Number.isFinite(v.duration); i++) {
            const d = v.duration;
            await seekWait(Math.max(0, d - 0.01));
            await sleep(40);
            if (!(v.duration > d + 0.01)) break;
          }
          await seekWait(v._waasOffset);
        }
        if (!Number.isFinite(v.duration) || v.duration <= 0) {
          URL.revokeObjectURL(url);
          return reject(new Error("Could not determine video duration (unsupported or corrupted file)."));
        }
        if (v.duration !== initialDuration) log("info", "video:duracion-corregida", { inicial: initialDuration, final: v.duration, desfase: v._waasOffset });
        resolve(v);
      };
      v.onerror = () => {
        clearTimeout(timer);
        URL.revokeObjectURL(url);
        const e = v.error;
        reject(new Error("The browser could not read the video" + (e ? ` (code ${e.code}: ${e.message || "unsupported format"})` : "")));
      };
      v.src = url;
      v._waasUrl = url;
    });
  }

  function seek(v, t) {
    return new Promise((resolve, reject) => {
      if (Math.abs(v.currentTime - t) < 0.0005 && v.readyState >= 2) return resolve();
      const timer = setTimeout(() => { v.removeEventListener("seeked", done); reject(new Error(`Timed out seeking to ${t.toFixed(2)} s`)); }, 8000);
      function done() { clearTimeout(timer); resolve(); }
      v.addEventListener("seeked", done, { once: true });
      v.currentTime = t;
    });
  }

  // Dimensiones de cualquier fuente dibujable: <video>, VideoFrame (GIF) o ImageBitmap (imagen).
  const srcW = (s) => s.videoWidth || s.displayWidth || s.width;
  const srcH = (s) => s.videoHeight || s.displayHeight || s.height;

  // Compute source and destination rectangles for Fit ("ajustar"), Center Crop ("recortar"), or Manual Crop ("manual").
  function computeDrawRect(vw, vh, mode, side, crop) {
    if (mode === "manual" && crop && Number.isFinite(crop.w) && Number.isFinite(crop.h) && crop.w > 0 && crop.h > 0) {
      const x = Math.max(0, Math.min(1, Number(crop.x) || 0));
      const y = Math.max(0, Math.min(1, Number(crop.y) || 0));
      const w = Math.max(0.01, Math.min(1 - x, Number(crop.w)));
      const h = Math.max(0.01, Math.min(1 - y, Number(crop.h)));
      const sx = x * vw;
      const sy = y * vh;
      const sw = Math.max(1, w * vw);
      const sh = Math.max(1, h * vh);
      const scale = Math.min(side / sw, side / sh);
      const dw = sw * scale;
      const dh = sh * scale;
      return { sx, sy, sw, sh, dx: (side - dw) / 2, dy: (side - dh) / 2, dw, dh };
    }
    const scale = mode === "recortar" ? Math.max(side / vw, side / vh) : Math.min(side / vw, side / vh);
    const dw = vw * scale;
    const dh = vh * scale;
    return { sx: 0, sy: 0, sw: vw, sh: vh, dx: (side - dw) / 2, dy: (side - dh) / 2, dw, dh };
  }

  function drawFrame(ctx, v, mode, side, crop = null) {
    const vw = srcW(v), vh = srcH(v);
    ctx.clearRect(0, 0, side, side);
    const r = computeDrawRect(vw, vh, mode, side, crop);
    ctx.drawImage(v, r.sx, r.sy, r.sw, r.sh, r.dx, r.dy, r.dw, r.dh);
  }

  async function probeVideo(file) {
    const v = await loadVideo(file);
    try {
      const offset = v._waasOffset || 0;
      return { duration: v.duration - offset, offset, width: v.videoWidth, height: v.videoHeight };
    } finally {
      URL.revokeObjectURL(v._waasUrl);
    }
  }

  function makeSnapper(side, mode, crop = null) {
    const canvas = new OffscreenCanvas(side, side);
    const ctx = canvas.getContext("2d");
    const fpCanvas = new OffscreenCanvas(32, 32);
    const fpCtx = fpCanvas.getContext("2d", { willReadFrequently: true });
    return (v) => {
      drawFrame(ctx, v, mode, side, crop);
      fpCtx.clearRect(0, 0, 32, 32);
      fpCtx.drawImage(canvas, 0, 0, 32, 32);
      const fp = fpCtx.getImageData(0, 0, 32, 32).data;
      return { bmpPromise: createImageBitmap(canvas), fp, used: false };
    };
  }

  // Captura reproduciendo el video y tomando cada cuadro mostrado (requestVideoFrameCallback).
  // Es mucho más rápida que saltar cuadro por cuadro en videos largos.
  function captureByPlayback(v, t0, dur, fps, side, mode, onProgress, signal, crop = null) {
    return new Promise((resolve, reject) => {
      if (typeof v.requestVideoFrameCallback !== "function") return reject(new Error("sin requestVideoFrameCallback"));
      const n = Math.max(1, Math.round(dur * fps));
      const T = Array.from({ length: n }, (_, k) => t0 + (k + 0.5) / fps);
      const tEnd = t0 + dur;
      const slots = new Array(n);
      const snap = makeSnapper(side, mode, crop);
      let next = 0, last = null, pendingFirst = 0, done = false, presented = 0;
      // El elemento se adjunta al documento (casi invisible) para que Chrome componga sus cuadros.
      v.style.cssText = "position:fixed;right:0;bottom:0;width:8px;height:8px;opacity:0.01;pointer-events:none;z-index:1";
      document.body.appendChild(v);
      let watchdog = setTimeout(() => finish(new Error("Playback produced no frames")), 2600);
      const finish = (err) => {
        if (done) return;
        done = true;
        clearTimeout(watchdog);
        v.pause();
        v.remove();
        if (err) {
          for (const s of new Set(slots.filter(Boolean).concat(last ? [last] : []))) s.bmpPromise.then((b) => b.close());
          return reject(err);
        }
        while (next < n && last) slots[next++] = last;
        if (last) last.used = true;
        resolve({ slots, presented });
      };
      const cb = (now, meta) => {
        if (done) return;
        if (signal && signal.aborted) return finish(new DOMException("Cancelled by user", "AbortError"));
        clearTimeout(watchdog);
        watchdog = setTimeout(() => finish(new Error("Playback stalled")), 2600);
        presented++;
        const mt = meta.mediaTime;
        // Los puntos de muestreo anteriores a este cuadro pertenecen al cuadro previo.
        while (next < n && T[next] < mt - 1e-4) {
          if (last) { slots[next++] = last; last.used = true; } else { pendingFirst++; next++; }
        }
        if (last && !last.used) last.bmpPromise.then((b) => b.close());
        last = snap(v);
        if (pendingFirst) { for (let i = 0; i < pendingFirst; i++) slots[i] = last; last.used = true; pendingFirst = 0; }
        if (onProgress && (presented % 4 === 0 || next >= n)) onProgress(`Reading frames ${Math.min(next, n)}/${n}`, Math.min(1, next / n));
        if (next >= n || mt >= tEnd || v.ended) return finish();
        v.requestVideoFrameCallback(cb);
      };
      v.addEventListener("ended", () => finish(), { once: true });
      seek(v, t0).then(() => {
        v.requestVideoFrameCallback(cb);
        // Pace sequential hardware decode at ~42 callbacks/sec (1.4x for 30fps) so ZERO 30fps frames are dropped on 60Hz+ screens
        v.muted = true;
        v.preservesPitch = false;
        v.playbackRate = Math.min(2.0, Math.max(1.0, 42 / fps));
        return v.play();
      }).catch((e) => finish(e));
    });
  }

  // Captura saltando cuadro por cuadro (respaldo, más lenta pero no depende de la reproducción).
  async function captureBySeeking(v, t0, dur, fps, side, mode, onProgress, signal, crop = null) {
    const n = Math.max(1, Math.round(dur * fps));
    const snap = makeSnapper(side, mode, crop);
    const maxT = Math.max(0, v.duration - 0.001);
    const slots = [];
    for (let i = 0; i < n; i++) {
      checkAbort(signal);
      // Se toma el cuadro en la mitad de cada intervalo: si el salto cae justo en el borde entre
      // dos cuadros, el navegador a veces devuelve el anterior y se pierden cuadros.
      await seek(v, Math.min(t0 + (i + 0.5) / fps, maxT));
      const s = snap(v);
      s.used = true;
      slots.push(s);
      if (onProgress && (i % 5 === 0 || i === n - 1)) onProgress(`Reading frames ${i + 1}/${n}`, (i + 1) / n);
    }
    return { slots, presented: n };
  }

  // Por defecto se salta cuadro por cuadro: es más lento pero exacto (cada instante recibe su cuadro).
  // La reproducción queda como respaldo si un salto se atasca.
  async function captureFrames(file, start, dur, fps, side, mode, onProgress, signal, method = "saltos", crop = null) {
    const t0 = performance.now();
    let v = await loadVideo(file);
    try {
      if (!v.videoWidth || !v.videoHeight) throw new Error("The video has no image track (audio-only?)");
      const offset = v._waasOffset || 0;
      const methods = method === "reproduccion" ? ["reproduccion", "saltos"] : ["saltos", "reproduccion"];
      let res, metodo;
      for (let i = 0; i < methods.length; i++) {
        metodo = methods[i];
        try {
          res = metodo === "saltos"
            ? await captureBySeeking(v, offset + start, dur, fps, side, mode, onProgress, signal, crop)
            : await captureByPlayback(v, offset + start, dur, fps, side, mode, onProgress, signal, crop);
          break;
        } catch (e) {
          if ((e && e.name === "AbortError") || i === methods.length - 1) throw e;
          log("info", "video:captura-respaldo", { fallo: metodo, motivo: String(e && e.message || e) });
          URL.revokeObjectURL(v._waasUrl);
          v = await loadVideo(file);
        }
      }
      // Resolver los bitmaps y deduplicar referencias.
      const frames = [];
      const cache = new Map();
      for (const s of res.slots) {
        if (!cache.has(s)) cache.set(s, { bmp: await s.bmpPromise, fp: s.fp });
        frames.push(cache.get(s));
      }
      let unique = 0;
      for (let i = 0; i < frames.length; i++) if (i === 0 || !sameFrameFp(frames[i].fp, frames[i - 1].fp)) unique++;
      log("info", "video:cuadros", { metodo, cuadros: frames.length, distintos: unique, mostrados: res.presented, fpsCaptura: fps, ladoCaptura: side, ms: Math.round(performance.now() - t0), ancho: v.videoWidth, alto: v.videoHeight, duracionVideo: v.duration, desfase: offset });
      if (offset > 0) log("info", "video:desfase", `El video empieza en ${offset.toFixed(3)} s; se compensó`);
      return frames;
    } finally {
      URL.revokeObjectURL(v._waasUrl);
      v.removeAttribute("src");
      v.load();
    }
  }

  // ---------------------------------------------------------------- GIF e imágenes
  // GIF, WebP animado y APNG se decodifican con ImageDecoder (WebCodecs): <video> no los abre.
  const animCache = new WeakMap(); // File -> { durs (ms por cuadro), width, height }

  function isAnimationFile(file) {
    return /^image\/(gif|webp|png|apng)$/i.test(file.type || "") || /\.(gif|webp|png|apng)$/i.test(file.name || "");
  }

  function imageType(file) {
    if (file.type && file.type.startsWith("image/")) return file.type;
    const ext = (file.name || "").split(".").pop().toLowerCase();
    return { gif: "image/gif", webp: "image/webp", png: "image/png", apng: "image/apng", jpg: "image/jpeg", jpeg: "image/jpeg" }[ext] || "image/gif";
  }

  async function openDecoder(file) {
    if (typeof ImageDecoder === "undefined") throw new Error("This browser cannot read animated GIFs (missing ImageDecoder). Use Chrome, Brave, Edge, Opera, or Vivaldi.");
    const type = imageType(file);
    if (!(await ImageDecoder.isTypeSupported(type))) throw new Error("The browser cannot read " + type + " images");
    const dec = new ImageDecoder({ data: await file.arrayBuffer(), type });
    await dec.completed;
    await dec.tracks.ready;
    return dec;
  }

  // Duración de cada cuadro. Los navegadores muestran a 100 ms los cuadros de GIF que dicen durar
  // 10 ms o menos (muchos GIF viejos dicen 0); aquí se hace lo mismo para que se vea igual.
  async function probeAnimation(file) {
    if (animCache.has(file)) return animCache.get(file);
    const dec = await openDecoder(file);
    try {
      const track = dec.tracks.selectedTrack;
      const n = track ? track.frameCount : 1;
      const durs = [];
      let width = 0, height = 0;
      for (let i = 0; i < n; i++) {
        const { image } = await dec.decode({ frameIndex: i });
        if (!i) { width = image.displayWidth; height = image.displayHeight; }
        const ms = image.duration != null ? image.duration / 1000 : 0;
        durs.push(ms > 10 ? ms : 100);
        image.close();
      }
      const info = { frames: n, durs, duration: n > 1 ? durs.reduce((a, b) => a + b, 0) / 1000 : 0, width, height, animated: n > 1 };
      animCache.set(file, info);
      return info;
    } finally {
      dec.close();
    }
  }

  // Captura un GIF a fps fijo durante dur segundos (si dur supera al GIF, este se repite).
  async function captureAnimation(file, dur, fps, side, mode, onProgress, signal, crop = null) {
    const t0 = performance.now();
    const info = await probeAnimation(file);
    const ends = [];
    let acc = 0;
    for (const d of info.durs) { acc += d; ends.push(acc); }
    const total = acc || 1;
    const n = Math.max(1, Math.round(dur * fps));
    const want = [];
    for (let i = 0; i < n; i++) {
      const t = (((i + 0.5) * 1000) / fps) % total;
      let k = 0;
      while (k < ends.length - 1 && ends[k] <= t) k++;
      want.push(k);
    }
    const needed = [...new Set(want)].sort((a, b) => a - b);
    const snap = makeSnapper(side, mode, crop);
    const byIndex = new Map();
    const dec = await openDecoder(file);
    try {
      for (let j = 0; j < needed.length; j++) {
        checkAbort(signal);
        const { image } = await dec.decode({ frameIndex: needed[j] });
        const s = snap(image);
        image.close();
        byIndex.set(needed[j], { bmp: await s.bmpPromise, fp: s.fp });
        if (onProgress && (j % 5 === 0 || j === needed.length - 1)) onProgress(`Reading GIF frames ${j + 1}/${needed.length}`, (j + 1) / needed.length);
      }
    } finally {
      dec.close();
    }
    const frames = want.map((k) => byIndex.get(k));
    log("info", "gif:cuadros", { cuadrosGif: info.frames, usados: needed.length, cuadros: frames.length, fpsCaptura: fps, ladoCaptura: side, duracionGif: info.duration, ms: Math.round(performance.now() - t0) });
    return frames;
  }

  // Imagen fija (JPG, PNG, WebP…). En un GIF se toma el primer cuadro.
  async function probeImage(file) {
    let bmp;
    try { bmp = await createImageBitmap(file); } catch (e) { throw new Error("The browser could not read the image (" + (e && e.message ? e.message : e) + ")"); }
    const out = { width: bmp.width, height: bmp.height, animated: false };
    bmp.close();
    if (isAnimationFile(file) && typeof ImageDecoder !== "undefined") {
      try { out.animated = (await probeAnimation(file)).animated; } catch (e) { /* se usa como imagen fija */ }
    }
    return out;
  }

  async function captureImage(file, side, mode, crop = null) {
    const bmp = await createImageBitmap(file);
    try {
      const s = makeSnapper(side, mode, crop)(bmp);
      return { bmp: await s.bmpPromise, fp: s.fp };
    } finally {
      bmp.close();
    }
  }

  // Línea de tiempo del sticker: los cuadros capturados (que cubren capDur) se reparten en dur
  // segundos. Si dur es mayor, la animación se repite ("repetir") o se queda en su último cuadro.
  function fitTimeline(captured, capDur, dur, fps, fit) {
    const n = Math.max(1, Math.round(dur * fps));
    if (n === captured.length) return captured;
    const out = new Array(n);
    for (let i = 0; i < n; i++) {
      const t = (i + 0.5) / fps;
      const tv = fit === "repetir" ? t % capDur : Math.min(t, capDur);
      out[i] = captured[Math.max(0, Math.min(captured.length - 1, Math.floor(tv * fps)))];
    }
    return out;
  }

  // ---------------------------------------------------------------- WebP
  function readChunks(bytes) {
    const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const tag = (o) => String.fromCharCode(bytes[o], bytes[o + 1], bytes[o + 2], bytes[o + 3]);
    if (tag(0) !== "RIFF" || tag(8) !== "WEBP") throw new Error("Canvas did not return a valid WebP");
    const chunks = [];
    let i = 12;
    while (i + 8 <= bytes.length) {
      const fourcc = tag(i);
      const size = dv.getUint32(i + 4, true);
      chunks.push({ fourcc, data: bytes.subarray(i + 8, i + 8 + size) });
      i += 8 + size + (size & 1);
    }
    return chunks;
  }

  function chunk(fourcc, data) {
    const pad = data.length & 1;
    const out = new Uint8Array(8 + data.length + pad);
    out.set(te.encode(fourcc), 0);
    new DataView(out.buffer).setUint32(4, data.length, true);
    out.set(data, 8);
    return out;
  }

  function concat(parts) {
    const len = parts.reduce((a, p) => a + p.length, 0);
    const out = new Uint8Array(len);
    let o = 0;
    for (const p of parts) { out.set(p, o); o += p.length; }
    return out;
  }

  function u24(arr, off, v) { arr[off] = v & 255; arr[off + 1] = (v >> 8) & 255; arr[off + 2] = (v >> 16) & 255; }

  // Codifica un cuadro como WebP estático y devuelve los sub-chunks de imagen (ALPH + VP8 / VP8L).
  async function encodeStaticFrame(bitmap, quality, canvas, ctx) {
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    const blob = await canvas.convertToBlob({ type: "image/webp", quality });
    if (blob.type !== "image/webp") throw new Error("This browser cannot encode WebP (returned " + blob.type + "). Use Chrome, Brave, Edge, Opera, or Vivaldi.");
    const bytes = new Uint8Array(await blob.arrayBuffer());
    const parts = readChunks(bytes).filter((c) => c.fourcc === "ALPH" || c.fourcc === "VP8 " || c.fourcc === "VP8L");
    if (!parts.some((c) => c.fourcc === "VP8 " || c.fourcc === "VP8L")) throw new Error("WebP missing image data");
    const payload = concat(parts.map((c) => chunk(c.fourcc, c.data)));
    const hasAlpha = parts.some((c) => c.fourcc === "ALPH" || c.fourcc === "VP8L");
    return { payload, hasAlpha };
  }

  function buildAnimatedWebp(frames, exif, side = SIDE) {
    // frames: [{payload, hasAlpha, durationMs}]
    const anyAlpha = frames.some((f) => f.hasAlpha);
    const vp8x = new Uint8Array(10);
    vp8x[0] = 0x02 | (anyAlpha ? 0x10 : 0) | (exif ? 0x08 : 0); // animación, alfa, EXIF
    u24(vp8x, 4, side - 1);
    u24(vp8x, 7, side - 1);
    const anim = new Uint8Array(6); // color de fondo 0 (transparente), bucle infinito
    const parts = [chunk("VP8X", vp8x), chunk("ANIM", anim)];
    for (const f of frames) {
      const hdr = new Uint8Array(16);
      u24(hdr, 0, 0); u24(hdr, 3, 0);
      u24(hdr, 6, side - 1); u24(hdr, 9, side - 1);
      u24(hdr, 12, Math.max(1, Math.min(0xffffff, f.durationMs)));
      hdr[15] = 0x02; // sin mezcla (cada cuadro reemplaza al anterior), sin descarte
      parts.push(chunk("ANMF", concat([hdr, f.payload])));
    }
    if (exif) parts.push(chunk("EXIF", exif));
    const body = concat(parts);
    const riff = new Uint8Array(12);
    riff.set(te.encode("RIFF"), 0);
    new DataView(riff.buffer).setUint32(4, 4 + body.length, true);
    riff.set(te.encode("WEBP"), 8);
    return concat([riff, body]);
  }

  // WebP fijo (un solo cuadro, sin animación) con los metadatos de WhatsApp.
  function buildStillWebp(frame, exif, side = SIDE) {
    const vp8x = new Uint8Array(10);
    vp8x[0] = (frame.hasAlpha ? 0x10 : 0) | (exif ? 0x08 : 0);
    u24(vp8x, 4, side - 1);
    u24(vp8x, 7, side - 1);
    const body = concat([chunk("VP8X", vp8x), frame.payload].concat(exif ? [chunk("EXIF", exif)] : []));
    const riff = new Uint8Array(12);
    riff.set(te.encode("RIFF"), 0);
    new DataView(riff.buffer).setUint32(4, 4 + body.length, true);
    riff.set(te.encode("WEBP"), 8);
    return concat([riff, body]);
  }

  function exifWhatsApp(meta) {
    // Bloque TIFF big-endian con un único tag 0x5741 ("WA") que contiene el JSON (igual que WhatsApp).
    const js = te.encode(JSON.stringify(meta));
    const out = new Uint8Array(26 + js.length);
    const dv = new DataView(out.buffer);
    out.set([0x4d, 0x4d, 0x00, 0x2a], 0);
    dv.setUint32(4, 8);
    dv.setUint16(8, 1);
    dv.setUint16(10, 0x5741);
    dv.setUint16(12, 7);
    dv.setUint32(14, js.length);
    dv.setUint32(18, 26);
    dv.setUint32(22, 0);
    out.set(js, 26);
    return out;
  }

  function sameBytes(a, b) {
    if (a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
    return true;
  }

  // Tolerant 32x32 frame fingerprint comparison (tol=2) so Brave Shields canvas farbling (±1 LSB)
  // and minor codec shimmer never defeat duplicate-frame deduplication.
  function sameFrameFp(a, b, tol = 2) {
    if (!a || !b || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) {
      if (Math.abs(a[i] - b[i]) > tol) return false;
    }
    return true;
  }

  // Elige qué cuadros capturados usar para un fps y cuánto dura cada uno.
  function plan(nCaptured, dur, fps, captureFps) {
    const totalMs = Math.round(dur * 1000);
    const count = Math.max(1, Math.round(dur * fps));
    const out = [];
    for (let k = 0; k < count; k++) {
      const startMs = Math.round((k * 1000) / fps);
      const endMs = k === count - 1 ? totalMs : Math.min(totalMs, Math.round(((k + 1) * 1000) / fps));
      const idx = Math.min(nCaptured - 1, Math.round((k * captureFps) / fps));
      out.push({ idx, durationMs: Math.max(1, endMs - startMs) });
    }
    return out;
  }

  // Codifica el sticker para un lado y fps dados. Empieza con la calidad del lado y la baja
  // solo si hace falta para no pasar de 1 MB.
  async function encodeWebp(an, side, fps, exifMeta, { onProgress, signal, syncMs = 0, still = false }) {
    const { frames, dur, captureFps } = an;
    const canvas = new OffscreenCanvas(side, side);
    const ctx = canvas.getContext("2d");
    const p = plan(frames.length, dur, fps, captureFps);
    const qStart = Q_BY_SIDE[side] || 0.5;
    const qList = [];
    for (let q = qStart; q >= Q_MIN - 1e-9; q -= 0.08) qList.push(+q.toFixed(2));
    if (qList[qList.length - 1] > Q_MIN) qList.push(Q_MIN);
    const attempts = [];
    let best = null;
    for (let i = 0; i < qList.length; i++) {
      const q = qList[i];
      // Con la muestra del análisis se salta directo a una calidad que probablemente quepa.
      if (an.sampleBytes && i < qList.length - 1) {
        if (best) {
          const ratio = sampleAvg(an, side, q) / sampleAvg(an, side, best.q);
          if (ratio > 0 && best.bytes.length * ratio > MAX_STICKER_BYTES * 0.98) { attempts.push({ q, saltado: true, previsto: Math.round(best.bytes.length * ratio) }); continue; }
        } else if (an.distinct && an.distinct[fps]) {
          const pred = (sampleAvg(an, side, q) + 32) * an.distinct[fps] + 500;
          if (pred > MAX_STICKER_BYTES * 1.02) { attempts.push({ q, saltado: true, previsto: Math.round(pred) }); continue; }
        }
      }
      const cache = new Map();
      const out = [];
      let prevF = null;
      for (let k = 0; k < p.length; k++) {
        checkAbort(signal);
        const f = frames[p[k].idx];
        const prev = out[out.length - 1];
        // Cuadro repetido (mismo criterio que la estimación): se alarga el anterior y no se codifica.
        if (prev && prevF && (f === prevF || sameFrameFp(f.fp, prevF.fp))) { prev.durationMs += p[k].durationMs; continue; }
        let enc = cache.get(f);
        if (!enc) { enc = await encodeStaticFrame(f.bmp, q, canvas, ctx); cache.set(f, enc); }
        prevF = f;
        if (prev && sameBytes(prev.payload, enc.payload)) prev.durationMs += p[k].durationMs;
        else out.push({ payload: enc.payload, hasAlpha: enc.hasAlpha, durationMs: p[k].durationMs });
        if (onProgress && k % 10 === 0) onProgress(`Encoding (${side} px, ${fps} fps, quality ${Math.round(q * 100)}) ${k + 1}/${p.length}`, (k + 1) / p.length);
      }
      // Always output animated WebP (2 frames for still images) so all stickers fit WhatsApp's animated pack cleanly
      const animFrames = out.length === 1
        ? [
            { payload: out[0].payload, hasAlpha: out[0].hasAlpha, durationMs: Math.max(100, Math.round((out[0].durationMs || 1000) / 2)) },
            { payload: out[0].payload, hasAlpha: out[0].hasAlpha, durationMs: Math.max(100, Math.round((out[0].durationMs || 1000) / 2)) },
          ]
        : out;
      if (syncMs > 0 && !still) animFrames[0] = { ...animFrames[0], durationMs: animFrames[0].durationMs + syncMs };
      const bytes = still ? buildStillWebp(out[0], exifWhatsApp(exifMeta), side) : buildAnimatedWebp(animFrames, exifWhatsApp(exifMeta), side);
      attempts.push({ q, bytes: bytes.length, cuadros: out.length });
      best = { bytes, side, fps, q, frames: out.length };
      if (bytes.length <= MAX_STICKER_BYTES) break;
    }
    log("info", "webp:intentos", { side, fps, intentos: attempts });
    if (!best || best.bytes.length > MAX_STICKER_BYTES) {
      throw new Error(`Exceeds 1 MB even at minimum quality (${Math.round(best.bytes.length / 1000)} KB). Choose lower fps or resolution.`);
    }
    return best;
  }

  function sampleAvg(an, side, q) {
    const m = an.sampleBytes && an.sampleBytes[side];
    if (!m) return 0;
    if (m[q] != null) return m[q];
    // Interpolación lineal entre las calidades medidas.
    const qs = Object.keys(m).map(Number).sort((x, y) => x - y);
    if (q <= qs[0]) return m[qs[0]];
    if (q >= qs[qs.length - 1]) return m[qs[qs.length - 1]];
    for (let i = 0; i < qs.length - 1; i++) if (q >= qs[i] && q <= qs[i + 1]) {
      const t = (q - qs[i]) / (qs[i + 1] - qs[i]);
      return m[qs[i]] + t * (m[qs[i + 1]] - m[qs[i]]);
    }
    return 0;
  }

  // ---------------------------------------------------------------- audio
  // El audio decodificado se guarda por archivo: la forma de onda y la creación no lo decodifican dos veces.
  const audioCache = new WeakMap();
  function decodeAudioFile(file) {
    if (!audioCache.has(file)) {
      const p = (async () => {
        const buf = await file.arrayBuffer();
        try {
          const dctx = new OfflineAudioContext(1, SAMPLE_RATE, SAMPLE_RATE);
          return await dctx.decodeAudioData(buf);
        } catch (e) {
          const err = new Error("Could not read audio. Does the file have sound? (" + (e && e.message ? e.message : e) + ")");
          err.cause = e;
          throw err;
        }
      })();
      p.catch(() => audioCache.delete(file));
      audioCache.set(file, p);
    }
    return audioCache.get(file);
  }

  // Duración y forma de onda (picos por tramo) de un archivo de audio o de video.
  async function probeAudio(file, buckets = 1200) {
    const d = await decodeAudioFile(file);
    const chans = Array.from({ length: d.numberOfChannels }, (_, c) => d.getChannelData(c));
    const per = Math.max(1, Math.floor(d.length / buckets));
    const peaks = new Float32Array(Math.ceil(d.length / per));
    let max = 0;
    for (let b = 0; b < peaks.length; b++) {
      let p = 0;
      const end = Math.min(d.length, (b + 1) * per);
      for (const ch of chans) for (let i = b * per; i < end; i += 4) { const a = Math.abs(ch[i]); if (a > p) p = a; }
      peaks[b] = p;
      if (p > max) max = p;
    }
    return { duration: d.duration, channels: d.numberOfChannels, peaks, peakMax: max };
  }

  async function extractAudio(file, start, dur, fadeMs = 0) {
    const decoded = await decodeAudioFile(file);
    if (decoded.duration < start + 0.05) throw new Error(`Audio is ${decoded.duration.toFixed(2)} s long and the clip starts at ${start.toFixed(2)} s`);
    const len = Math.max(1, Math.round(dur * SAMPLE_RATE));
    const octx = new OfflineAudioContext(1, len, SAMPLE_RATE);
    const src = octx.createBufferSource();
    src.buffer = decoded;
    src.connect(octx.destination); // mezcla a mono
    src.start(0, start, dur);
    const rendered = await octx.startRendering();
    const pcm = rendered.getChannelData(0);
    // Fundido muy corto en los bordes: un corte a mitad de una onda suena como un "clic".
    if (fadeMs > 0) {
      const f = Math.min(Math.floor(pcm.length / 2), Math.round((fadeMs / 1000) * SAMPLE_RATE));
      for (let i = 0; i < f; i++) { const g = i / f; pcm[i] *= g; pcm[pcm.length - 1 - i] *= g; }
    }
    let peak = 0, sumsq = 0;
    for (let i = 0; i < pcm.length; i++) { const a = Math.abs(pcm[i]); if (a > peak) peak = a; sumsq += pcm[i] * pcm[i]; }
    const rms = Math.sqrt(sumsq / pcm.length);
    log("info", "audio:pcm", { canalesOriginales: decoded.numberOfChannels, rateOriginal: decoded.sampleRate, duracionAudio: decoded.duration, muestras: pcm.length, pico: +peak.toFixed(4), rms: +rms.toFixed(4) });
    if (peak < 0.0005) log("warn", "audio:silencio", "El tramo elegido parece no tener sonido");
    return pcm;
  }

  async function encodeOpus(pcm, bitrate = 32000) {
    if (typeof AudioEncoder === "undefined") throw new Error("This browser lacks WebCodecs (AudioEncoder). Use Chrome, Brave, Edge, Opera, or Vivaldi.");
    const base = { codec: "opus", sampleRate: SAMPLE_RATE, numberOfChannels: 1, bitrate };
    const candidates = [
      { ...base, bitrateMode: "variable", opus: { frameDuration: 20000, complexity: 10, application: "voip", signal: "voice" } },
      { ...base, bitrateMode: "variable", opus: { frameDuration: 20000 } },
      base,
    ];
    let config = null;
    for (const c of candidates) {
      try { if ((await AudioEncoder.isConfigSupported(c)).supported) { config = c; break; } } catch (e) { /* probar siguiente */ }
    }
    if (!config) throw new Error("This browser cannot encode Opus with WebCodecs");
    const packets = [];
    let description = null;
    let encError = null;
    const enc = new AudioEncoder({
      output: (chunkOut, meta) => {
        const b = new Uint8Array(chunkOut.byteLength);
        chunkOut.copyTo(b);
        packets.push(b);
        if (!description && meta && meta.decoderConfig && meta.decoderConfig.description) {
          const d = meta.decoderConfig.description;
          description = d instanceof ArrayBuffer ? new Uint8Array(d) : new Uint8Array(d.buffer, d.byteOffset, d.byteLength);
        }
      },
      error: (e) => { encError = e; },
    });
    enc.configure(config);
    const BLOCK = 960 * 50;
    for (let i = 0; i < pcm.length; i += BLOCK) {
      const n = Math.min(BLOCK, pcm.length - i);
      const data = new Float32Array(pcm.subarray(i, i + n));
      const ad = new AudioData({ format: "f32-planar", sampleRate: SAMPLE_RATE, numberOfFrames: n, numberOfChannels: 1, timestamp: Math.round((i / SAMPLE_RATE) * 1e6), data });
      enc.encode(ad);
      ad.close();
    }
    await enc.flush();
    enc.close();
    if (encError) throw encError;
    let preSkip = 312;
    if (description && description.length >= 12 && String.fromCharCode(...description.subarray(0, 8)) === "OpusHead") {
      preSkip = description[10] | (description[11] << 8);
    }
    return { packets, preSkip, config };
  }

  // Ogg (RFC 3533) + encapsulado Opus (RFC 7845)
  const CRC_TABLE = (() => {
    const t = new Uint32Array(256);
    for (let i = 0; i < 256; i++) {
      let r = i << 24;
      for (let j = 0; j < 8; j++) r = r & 0x80000000 ? (r << 1) ^ 0x04c11db7 : r << 1;
      t[i] = r >>> 0;
    }
    return t;
  })();
  function oggCrc(bytes) {
    let c = 0;
    for (let i = 0; i < bytes.length; i++) c = ((c << 8) ^ CRC_TABLE[((c >>> 24) ^ bytes[i]) & 0xff]) >>> 0;
    return c >>> 0;
  }
  function oggPage(headerType, granule, serial, seq, packetList) {
    const lacing = [];
    for (const p of packetList) {
      let len = p.length;
      while (len >= 255) { lacing.push(255); len -= 255; }
      lacing.push(len);
    }
    if (lacing.length > 255) throw new Error("Ogg page has too many segments");
    const dataLen = packetList.reduce((a, p) => a + p.length, 0);
    const page = new Uint8Array(27 + lacing.length + dataLen);
    const dv = new DataView(page.buffer);
    page.set(te.encode("OggS"), 0);
    page[4] = 0;
    page[5] = headerType;
    dv.setBigInt64(6, BigInt(granule), true);
    dv.setUint32(14, serial, true);
    dv.setUint32(18, seq, true);
    dv.setUint32(22, 0, true);
    page[26] = lacing.length;
    page.set(lacing, 27);
    let o = 27 + lacing.length;
    for (const p of packetList) { page.set(p, o); o += p.length; }
    dv.setUint32(22, oggCrc(page), true);
    return page;
  }
  function buildOggOpus(packets, preSkip, totalSamples) {
    const serial = crypto.getRandomValues(new Uint32Array(1))[0];
    const head = new Uint8Array(19);
    head.set(te.encode("OpusHead"), 0);
    head[8] = 1; head[9] = 1;
    new DataView(head.buffer).setUint16(10, preSkip, true);
    new DataView(head.buffer).setUint32(12, SAMPLE_RATE, true);
    const vendor = te.encode("WAAudioStickers");
    const tags = new Uint8Array(8 + 4 + vendor.length + 4);
    tags.set(te.encode("OpusTags"), 0);
    new DataView(tags.buffer).setUint32(8, vendor.length, true);
    tags.set(vendor, 12);
    const pages = [oggPage(0x02, 0, serial, 0, [head]), oggPage(0x00, 0, serial, 1, [tags])];
    const finalGranule = preSkip + totalSamples;
    const PER_PAGE = 50; // ~1 s por página con cuadros de 20 ms
    let seq = 2;
    for (let i = 0; i < packets.length; i += PER_PAGE) {
      const group = packets.slice(i, i + PER_PAGE);
      const last = i + PER_PAGE >= packets.length;
      const granule = last ? finalGranule : Math.min(finalGranule, preSkip + (i + group.length) * 960);
      pages.push(oggPage(last ? 0x04 : 0x00, granule, serial, seq++, group));
    }
    return concat(pages);
  }

  async function sha256b64(bytes) {
    const h = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
    let s = "";
    for (const b of h) s += String.fromCharCode(b);
    return btoa(s);
  }

  async function verifyOgg(bytes) {
    try {
      const ctx = new OfflineAudioContext(1, SAMPLE_RATE, SAMPLE_RATE);
      const buf = await ctx.decodeAudioData(bytes.slice().buffer);
      return { ok: true, duracion: +buf.duration.toFixed(3) };
    } catch (e) {
      return { ok: false, error: String(e && e.message ? e.message : e) };
    }
  }

  // ---------------------------------------------------------------- metadatos del sticker
  // WhatsApp muestra el nombre del paquete y el autor bajo el sticker. Los stickers con el mismo
  // paquete y autor comparten identificador (se calcula a partir de ambos) para agruparse.
  function randomUuid() {
    if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") return crypto.randomUUID();
    const b = new Uint8Array(16);
    crypto.getRandomValues(b);
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    const x = Array.from(b, (v) => v.toString(16).padStart(2, "0")).join("");
    return `${x.slice(0, 8)}-${x.slice(8, 12)}-${x.slice(12, 16)}-${x.slice(16, 20)}-${x.slice(20, 32)}`;
  }
  async function packIdFor(packName, publisher) {
    if (!packName && !publisher) return randomUuid();
    const h = new Uint8Array(await crypto.subtle.digest("SHA-256", te.encode("stickers-con-sonido|" + packName + "|" + publisher)));
    const x = Array.from(h.subarray(0, 16), (b) => b.toString(16).padStart(2, "0")).join("");
    return `${x.slice(0, 8)}-${x.slice(8, 12)}-${x.slice(12, 16)}-${x.slice(16, 20)}-${x.slice(20, 32)}`;
  }
  async function stickerMeta({ packName = "", publisher = "", soundSha }) {
    packName = String(packName || "").trim().slice(0, 128);
    publisher = String(publisher || "").trim().slice(0, 128);
    const meta = { "sticker-pack-id": await packIdFor(packName, publisher) };
    if (packName) meta["sticker-pack-name"] = packName;
    if (publisher) meta["sticker-pack-publisher"] = publisher;
    meta.emojis = ["😂", "🔥"];
    if (soundSha) meta["sound-sha256"] = soundSha;
    return meta;
  }
  // Cambia los metadatos (EXIF) de un sticker ya creado sin volver a codificarlo.
  async function retagWebp(blob, { packName, publisher, soundSha }) {
    const bytes = new Uint8Array(await blob.arrayBuffer());
    const chunks = readChunks(bytes).filter((c) => c.fourcc !== "EXIF");
    const vp8x = chunks.find((c) => c.fourcc === "VP8X");
    if (vp8x) { const d = new Uint8Array(vp8x.data); d[0] |= 0x08; vp8x.data = d; }
    const meta = await stickerMeta({ packName, publisher, soundSha });
    const body = concat([te.encode("WEBP")].concat(chunks.map((c) => chunk(c.fourcc, c.data)), [chunk("EXIF", exifWhatsApp(meta))]));
    const riff = new Uint8Array(8);
    riff.set(te.encode("RIFF"), 0);
    new DataView(riff.buffer).setUint32(4, body.length, true);
    return new Blob([concat([riff, body])], { type: "image/webp" });
  }

  // ---------------------------------------------------------------- API pública
  // Paso 1: captura el tramo una sola vez y estima cuánto pesaría cada combinación de
  // resolución y fps. Los cuadros quedan en memoria para crear el sticker sin recapturar.
  //
  // Fuentes:
  // - visual: { kind: "video" | "gif" | "image", file, start, dur }  (un GIF se usa completo: start 0)
  // - audio:  { file, start, dur }  (puede ser otro archivo; por defecto, el mismo video y tramo)
  // - fit, cuando la imagen y el audio duran distinto:
  //   "repetir"       el sticker dura lo que el audio y la animación se repite;
  //   "congelar"      el sticker dura lo que el audio y queda en el último cuadro;
  //   "independiente" cada uno conserva su duración (WhatsApp no exige que coincidan).
  // Si la animación es más larga que el audio, con "repetir"/"congelar" se corta al largo del audio.
  // Una imagen fija siempre dura lo que el audio.
  async function analyze({ file, start = 0, duration, mode = "ajustar", crop = null, visual, audio, fit = "repetir", onProgress, signal }) {
    if (!visual) visual = { kind: "video", file, start, dur: duration };
    const hasAudio = !!(audio && audio.file && audio.dur > 0);
    const prog = onProgress || (() => {});
    const t0 = performance.now();
    const vDur = visual.kind === "image" ? (hasAudio ? audio.dur : 2.0) : visual.dur;
    const rawDur = visual.kind === "image" || (hasAudio && fit !== "independiente") ? (hasAudio ? audio.dur : vDur) : vDur;
    // WhatsApp Android animated stickers must be <= 10 seconds
    const dur = Math.min(10, Math.max(0.3, rawDur));
    const capDur = Math.min(vDur, dur);
    const base = { file: visual.file, start: visual.start || 0, visual, audio: hasAudio ? audio : null, fit, dur, vDur, mode, crop };

    if (visual.kind === "image") {
      log("info", "analizar:parametros", { tipo: "imagen", archivo: visual.file.name, bytes: visual.file.size, duracionAudio: hasAudio ? audio.dur : 0, modo: mode, crop });
      prog("Reading image…", 0.3);
      const f = await captureImage(visual.file, SIDE, mode, crop);
      const cells = [{ side: SIDE, fps: 1, estado: "ok", score: SIDE }];
      const an = { ...base, frames: [f], captureFps: 1, captureSide: SIDE, distinct: { 1: 1 }, cells, auto: cells[0], ms: Math.round(performance.now() - t0) };
      prog("Image ready", 1);
      return an;
    }

    const captureFps = captureFpsFor(dur);
    const slots = Math.ceil(capDur * captureFps);
    const maxVideoSide = dur <= 4 ? 384 : 320;
    const captureSide = Math.max(160, Math.min(maxVideoSide, Math.floor(Math.sqrt(CAPTURE_MEM_BYTES / (4 * slots)))));
    log("info", "analizar:parametros", {
      tipo: visual.kind, archivo: visual.file.name, bytes: visual.file.size, inicio: visual.start || 0, duracionImagen: vDur,
      audioAparte: hasAudio && audio.file !== visual.file, duracionAudio: hasAudio ? audio.dur : 0, ajuste: fit, duracionSticker: dur, modo: mode, crop, captureFps, captureSide,
    });
    const capProg = (t, f) => prog(t, f * 0.8);
    // Fast sequential hardware playback first on mobile, falling back to seeking if needed
    const captured = visual.kind === "gif"
      ? await captureAnimation(visual.file, capDur, captureFps, captureSide, mode, capProg, signal, crop)
      : await captureFrames(visual.file, visual.start || 0, capDur, captureFps, captureSide, mode, capProg, signal, "reproduccion", crop);
    const frames = fitTimeline(captured, capDur, dur, captureFps, fit);
    try {
      const sides = SAMPLE_SIDES.filter((x) => x <= captureSide);
      if (!sides.length) sides.push(160);
      const fpsList = FPS_LIST.filter((x) => x <= captureFps);
      const distinct = {};
      for (const f of fpsList) {
        const p = plan(frames.length, dur, f, captureFps);
        let d = 0;
        for (let k = 0; k < p.length; k++) {
          const a = frames[p[k].idx], b = k ? frames[p[k - 1].idx] : null;
          if (!b || (a !== b && !sameFrameFp(a.fp, b.fp))) d++;
        }
        distinct[f] = d;
      }
      // Fast mobile estimation: 5 spread sample frames across 7 tiers x 3 qualities (~105 fast encodes, ~0.25s!)
      const uniq = [];
      for (let i = 0; i < frames.length; i++) if (!i || (frames[i] !== frames[i - 1] && !sameFrameFp(frames[i].fp, frames[i - 1].fp))) uniq.push(frames[i]);
      const M = Math.min(5, uniq.length);
      const sample = Array.from({ length: M }, (_, i) => uniq[Math.min(uniq.length - 1, Math.floor(((i + ((i * 0.618) % 1)) * uniq.length) / M))]);
      const sampleBytes = {};
      let done = 0;
      for (const side of sides) {
        const canvas = new OffscreenCanvas(side, side);
        const ctx = canvas.getContext("2d");
        sampleBytes[side] = {};
        for (const q of [Q_BY_SIDE[side], Q_MID, Q_MIN]) {
          if (sampleBytes[side][q] != null) continue;
          let sum = 0;
          for (const f of sample) { checkAbort(signal); sum += (await encodeStaticFrame(f.bmp, q, canvas, ctx)).payload.length; }
          sampleBytes[side][q] = sum / sample.length;
        }
        prog("Optimizing 30fps quality…", 0.8 + (0.2 * ++done) / sides.length);
      }
      const overhead = 32; // cabecera ANMF + chunk
      const cells = [];
      for (const side of SIDES) for (const fps of FPS_LIST) {
        if (!sampleBytes[side] || distinct[fps] == null) { cells.push({ side, fps, estado: "fuera" }); continue; }
        const n = distinct[fps];
        const qHi = Q_BY_SIDE[side];
        const bHi = sampleBytes[side][qHi];
        const bMid = sampleBytes[side][Q_MID];
        const bLo = sampleBytes[side][Q_MIN];
        const est = (bHi + overhead) * n + 400;
        const estMid = (bMid + overhead) * n + 400;
        const estMin = (bLo + overhead) * n + 400;
        // Estimate the WebP quality at which (side, fps) comfortably fits SAFE_BYTES so 30fps isn't needlessly dropped to 15fps.
        const bTarget = Math.max(0, (SAFE_BYTES - 400) / Math.max(1, n) - overhead);
        let qEst = Q_MIN;
        if (bHi <= bTarget) qEst = qHi;
        else if (bMid <= bTarget) qEst = Q_MID + ((bTarget - bMid) / Math.max(1, bHi - bMid)) * (qHi - Q_MID);
        else if (bLo <= bTarget) qEst = Q_MIN + ((bTarget - bLo) / Math.max(1, bMid - bLo)) * (Q_MID - Q_MIN);
        const estado = (est <= SAFE_BYTES || (estMid <= SAFE_BYTES && qEst >= 0.28)) ? "ok" : estMin <= MAX_STICKER_BYTES ? "baja" : "no";
        cells.push({ side, fps, est: Math.round(est), estMin: Math.round(estMin), qEst: +qEst.toFixed(2), estado, score: score(side, fps, qEst) });
      }
      const pick = (st) => cells.filter((c) => c.estado === st).sort((x, y) => y.score - x.score)[0];
      const auto = pick("ok") || pick("baja") || null;
      const an = { ...base, frames, captureFps, captureSide, sampleBytes, distinct, cells, auto, ms: Math.round(performance.now() - t0) };
      log("info", "analizar:resultado", {
        ms: an.ms, captureFps, captureSide, distintos: distinct, muestra: M,
        auto: auto && { side: auto.side, fps: auto.fps, est: auto.est, estado: auto.estado },
        caben: cells.filter((c) => c.estado === "ok").length, conMenosCalidad: cells.filter((c) => c.estado === "baja").length,
      });
      prog("Options ready", 1);
      return an;
    } catch (e) {
      release({ frames });
      throw e;
    }
  }

  function release(an) {
    if (!an || !an.frames) return;
    for (const f of new Set(an.frames)) { try { f.bmp.close(); } catch (e) { /* ya cerrado */ } }
    an.frames = null;
  }

  // Paso 2: codifica el audio y el sticker con la combinación elegida.
  async function create(an, { side, fps, syncMs = 0, still = false, audio = null, onProgress, signal, packName = "", publisher = "" }) {
    if (!an || !an.frames) throw new Error("Calculate options for the clip first");
    syncMs = Math.max(0, Math.min(1000, Math.round(+syncMs || 0)));
    still = !!still && an.visual.kind === "image";
    const prog = onProgress || (() => {});
    const t0 = performance.now();
    const { dur } = an;
    const A = audio || an.audio;
    const cell = an.cells.find((c) => c.side === side && c.fps === fps);
    log("info", "crear:parametros", { side, fps, compensacionMs: syncMs, estatico: still, estimado: cell && cell.est, estado: cell && cell.estado });

    // Optional audio extraction (gracefully skips if video is silent or image has no audio)
    let ogg = null;
    let soundSha = "";
    let bitrate = 0;
    if (A && A.file && A.dur > 0) {
      try {
        bitrate = Math.max(12000, Math.min(32000, Math.floor((0.9 * MAX_AUDIO_BYTES * 8) / A.dur)));
        prog("Extracting audio…", 0);
        const pcm = await extractAudio(A.file, A.start, Math.min(A.dur, dur), A.file !== an.visual.file ? 8 : 0);
        checkAbort(signal);
        prog("Encoding audio…", 0.08);
        const { packets, preSkip } = await encodeOpus(pcm, bitrate);
        const oggBuf = buildOggOpus(packets, preSkip, pcm.length);
        if (oggBuf.length <= MAX_AUDIO_BYTES) {
          const oggCheck = await verifyOgg(oggBuf);
          if (oggCheck.ok) {
            ogg = oggBuf;
            soundSha = await sha256b64(ogg);
          }
        }
      } catch (e) {
        if (e && e.name === "AbortError") throw e;
        // Silent video or undecodable audio track — still create the animated sticker cleanly!
        log("info", "audio:omitido", String(e && e.message || e));
      }
    }

    const exifMeta = await stickerMeta({ packName, publisher, soundSha });
    const w = await encodeWebp(an, side, fps, exifMeta, { onProgress: prog, signal, syncMs, still: false });
    const info = {
      tipo: an.visual.kind, ajuste: an.fit,
      duracion: dur, duracionAudio: ogg && A ? Math.min(A.dur, dur) : 0, segundosAudio: ogg && A ? Math.max(1, Math.round(Math.min(A.dur, dur))) : 0,
      fps: an.visual.kind === "image" ? null : w.fps, calidad: w.q, lado: w.side, cuadros: w.frames, isAnimated: true,
      compensacionMs: syncMs, webpBytes: w.bytes.length, estimado: cell && cell.est,
      oggBytes: ogg ? ogg.length : 0, audioKbps: ogg ? Math.round(bitrate / 1000) : 0, soundSha256: soundSha,
      paquete: exifMeta["sticker-pack-name"] || "", autor: exifMeta["sticker-pack-publisher"] || "",
      msTotal: Math.round(performance.now() - t0),
    };
    log("info", "crear:resultado", info);
    prog("Ready", 1);
    return {
      webp: new Blob([w.bytes], { type: "image/webp" }),
      ogg: ogg ? new Blob([ogg], { type: "audio/ogg; codecs=opus" }) : null,
      info,
    };
  }

  // Atajo (pruebas): analizar + elegir (automático o fijo) + crear.
  async function convert({ file, start = 0, duration, mode = "ajustar", crop = null, visual, audio, fit, still = false, syncMs = 0, side = "auto", fps = "auto", onProgress, signal }) {
    const an = await analyze({ file, start, duration, mode, crop, visual, audio, fit, onProgress, signal });
    try {
      let c = an.auto;
      if (side !== "auto" || fps !== "auto") {
        const ok = an.cells.filter((x) => (side === "auto" || x.side === +side) && (fps === "auto" || x.fps === +fps) && x.estado !== "no" && x.estado !== "fuera");
        c = ok.sort((x, y) => y.score - x.score)[0];
      }
      if (!c) throw new Error("No combination fits under 1 MB for this clip");
      const r = await create(an, { side: c.side, fps: c.fps, syncMs, still, onProgress, signal });
      r.analysis = { auto: an.auto, cells: an.cells, ms: an.ms, captureFps: an.captureFps, captureSide: an.captureSide };
      return r;
    } finally {
      release(an);
    }
  }

  // Comprobaciones del navegador para el diagnóstico.
  async function capabilities() {
    const out = { offscreenCanvas: typeof OffscreenCanvas !== "undefined", webCodecsAudio: typeof AudioEncoder !== "undefined" };
    try {
      const c = new OffscreenCanvas(4, 4);
      c.getContext("2d").fillRect(0, 0, 2, 2);
      const b = await c.convertToBlob({ type: "image/webp", quality: 0.5 });
      out.webpEncode = b.type;
    } catch (e) { out.webpEncode = "error: " + e.message; }
    if (out.webCodecsAudio) {
      try { out.opus = (await AudioEncoder.isConfigSupported({ codec: "opus", sampleRate: 48000, numberOfChannels: 1, bitrate: 32000 })).supported; } catch (e) { out.opus = "error: " + e.message; }
    }
    return out;
  }

  WAAS.convert = convert;
  WAAS.probeVideo = probeVideo;
  WAAS.probeAudio = probeAudio;
  WAAS.probeImage = probeImage;
  WAAS.probeAnimation = probeAnimation;
  WAAS.isAnimationFile = isAnimationFile;
  WAAS.capabilities = capabilities;
  WAAS.analyze = analyze;
  WAAS.retagWebp = retagWebp;
  WAAS.create = create;
  WAAS.release = release;
  WAAS.limits = { SIDE, MAX_STICKER_BYTES, MAX_AUDIO_BYTES, SIDES, FPS_LIST };
  WAAS._internals = { buildOggOpus, buildAnimatedWebp, buildStillWebp, fitTimeline, exifWhatsApp, readChunks, plan, sha256b64, score, computeDrawRect, drawFrame, sameFrameFp };
})();
