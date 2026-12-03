// SoundSticker Android — 100% Zero-Login Sticker & Meme Clip Studio Controller.
(() => {
  const WAAS = (window.WAAS = window.WAAS || {});
  const $ = (id) => document.getElementById(id);
  const MIN_LEN = 0.3;
  const MAX_STICKER_SEC = 10.0;
  const DEFAULT_LEN = 5.0;

  // ============================================================ Native Android RPC Bridge
  const pendingRpc = new Map();
  const eventListeners = new Map();

  window.__onNativeResponse = (reqId, res) => {
    const p = pendingRpc.get(reqId);
    if (!p) return;
    pendingRpc.delete(reqId);
    if (res && res.ok) p.resolve(res);
    else {
      const err = new Error((res && res.error) || "La acción falló");
      if (res && res.cancelled) err.name = "AbortError";
      p.reject(err);
    }
  };

  window.__onNativeEvent = (name, data) => {
    const set = eventListeners.get(name);
    if (set) set.forEach((fn) => { try { fn(data); } catch (e) { console.error(e); } });
  };

  function onNativeEvent(name, fn) {
    if (!eventListeners.has(name)) eventListeners.set(name, new Set());
    eventListeners.get(name).add(fn);
  }

  function nativeCall(method, args = []) {
    return new Promise((resolve, reject) => {
      if (!window.AndroidStudio || typeof window.AndroidStudio[method] !== "function") {
        return reject(new Error("Puente Android no disponible (" + method + ")"));
      }
      const reqId = "m_" + Date.now().toString(36) + "_" + Math.random().toString(36).slice(2, 7);
      pendingRpc.set(reqId, { resolve, reject });
      try {
        window.AndroidStudio[method](reqId, ...args);
      } catch (e) {
        pendingRpc.delete(reqId);
        reject(e);
      }
    });
  }

  async function blobToBase64(blob) {
    if (!blob) return "";
    const buf = new Uint8Array(await blob.arrayBuffer());
    const CHUNK = 0x4000;
    let bin = "";
    for (let i = 0; i < buf.length; i += CHUNK) {
      bin += String.fromCharCode.apply(null, buf.subarray(i, i + CHUNK));
    }
    return btoa(bin);
  }

  async function fetchLocalFile(localUrl, filename, mimeType) {
    const res = await fetch(localUrl);
    if (!res.ok) throw new Error("No se pudo leer el archivo temporal (HTTP " + res.status + ")");
    const blob = await res.blob();
    return new File([blob], filename || "media", { type: mimeType || blob.type || "application/octet-stream" });
  }

  const fmtT = (t) => (t >= 60 ? Math.floor(t / 60) + ":" + (t % 60).toFixed(2).padStart(5, "0") : t.toFixed(2) + " s");
  const fmtB = (b) => (b >= 1e6 ? (b / 1e6).toFixed(2) + " MB" : Math.round(b / 1000) + " KB");
  const looksLikeYtUrl = (s) => /(?:youtube\.com\/(?:watch\?|shorts\/|embed\/|live\/)|youtu\.be\/)/i.test(String(s || "").trim());
  const looksLikeIgUrl = (s) => /(?:instagram\.com|instagr\.am)\/(?:[^/\s]+\/)?(?:reel|reels|p|tv|share)\//i.test(String(s || "").trim());

  // ============================================================ App State
  const state = {
    sourceTab: "youtube",
    ytFilter: "all",
    ytItems: [],
    ytSeen: new Set(),
    ytToken: null,
    ytCollapsed: false,
    loadedTitle: "",
    sourceCacheFileName: null,
    // Visual & optional Audio
    visualKind: null, // "video" | "image" | "gif"
    visualFile: null,
    visualUrl: null,
    gifDuration: 0,
    audioFile: null,
    audioSeparate: false,
    // Trimmer ranges
    vDur: 0, vOffset: 0, vStart: 0, vEnd: 0, vPh: 0, vStopAt: null,
    aDur: 0, aStart: 0, aEnd: 0, aPh: 0, aStopAt: null, aPeaks: null, aPeakMax: 1, aUrl: null,
    // Framing & Manual Crop
    mode: "ajustar",
    crop: { vw: 0, vh: 0, x: 0, y: 0, w: 0, h: 0, lock: true, hasFrame: false, mediaKey: "" },
    // Creation
    creating: false,
    createAbort: null,
    result: null,
    resultUrls: [],
    waConnected: false,
    waPhone: null,
    waState: "unlinked",
  };

  // Restore Pack/Author metadata & phone
  $("packIn").value = localStorage.getItem("ss_pack") || "";
  $("authorIn").value = localStorage.getItem("ss_author") || "";
  $("waPhoneIn").value = localStorage.getItem("ss_phone") || "";
  $("packIn").addEventListener("change", () => localStorage.setItem("ss_pack", $("packIn").value));
  $("authorIn").addEventListener("change", () => localStorage.setItem("ss_author", $("authorIn").value));
  $("waPhoneIn").addEventListener("change", () => localStorage.setItem("ss_phone", $("waPhoneIn").value));

  // ============================================================ Native Pure-Kotlin WhatsApp Audio Bridge
  let waPollTimer = null;

  function syncWaUi() {
    const conn = state.waConnected;
    $("waStatusPill").className = "wa-pill" + (conn ? " ok" : "");
    $("waStatusPill").textContent = conn ? "● WA vinculado" : (state.waState === "connecting" ? "⏳ Conectando…" : "🔗 Vincular WA");
    $("sendAudioWaBtn").textContent = conn
      ? "🔊 Enviar sticker con sonido a mí (mi chat)"
      : "🔗 Envío directo (opcional, con riesgo)";
    $("sendAudioWaBtn").className = (conn ? "act" : "sec") + " big-cta full-btn";
    $("waTargetRow").classList.toggle("hidden", !conn);
    $("waModalUnlinked").classList.toggle("hidden", conn);
    $("waModalConnected").classList.toggle("hidden", !conn);
    if (conn && state.waPhone) {
      $("waConnPhone").textContent = `Vinculado (+${state.waPhone})`;
    }
    ux?.syncUi();
  }

  async function refreshNativeWaStatus() {
    try {
      const res = await nativeCall("getNativeWaStatus");
      const wasConnected = state.waConnected;
      state.waConnected = !!res.connected;
      state.waState = res.state || "unlinked";
      state.waPhone = res.phone || null;
      syncWaUi();
      if (state.waConnected && !wasConnected) {
        ux?.refreshRecentChats();
      }
      if (res.pairingCode && !state.waConnected) {
        $("waCodeText").textContent = res.pairingCode;
        $("waCodeBox").classList.remove("hidden");
        $("waModalStatus").textContent = "Esperando la confirmación en WhatsApp…";
        $("waModalStatus").className = "status";
      } else if (state.waConnected && !wasConnected && !$("waModal").classList.contains("hidden")) {
        $("waModalStatus").textContent = "✓ ¡Vinculado! Ya podés enviar stickers con sonido 🔊.";
        $("waModalStatus").className = "status ok";
        setTimeout(() => closeWaModal(), 1200);
      } else if (res.error && !state.waConnected && !$("waModal").classList.contains("hidden")) {
        $("waModalStatus").textContent = res.error;
        $("waModalStatus").className = "status err";
      }
    } catch { /* ignore */ }
  }

  function openWaModal() {
    $("waModal").classList.remove("hidden");
    $("waModalStatus").textContent = "";
    refreshNativeWaStatus();
    clearInterval(waPollTimer);
    waPollTimer = setInterval(refreshNativeWaStatus, 2000);
  }

  function closeWaModal() {
    $("waModal").classList.add("hidden");
    clearInterval(waPollTimer);
    waPollTimer = null;
  }

  $("waStatusPill").addEventListener("click", openWaModal);
  $("waModalClose").addEventListener("click", closeWaModal);
  $("waModal").addEventListener("click", (ev) => { if (ev.target === $("waModal")) closeWaModal(); });

  // Restore saved country code (default India +91) and local phone number
  (() => {
    const savedCc = localStorage.getItem("ss_cc");
    if (savedCc !== null && $("waCountryCode")) {
      const hasOpt = [...$("waCountryCode").options].some((o) => o.value === savedCc);
      if (hasOpt) $("waCountryCode").value = savedCc;
    }
    const savedLocal = localStorage.getItem("ss_phone_local");
    if (savedLocal && $("waPhoneIn")) $("waPhoneIn").value = savedLocal;
  })();

  function buildFullPairingPhone(countryCode, rawInput) {
    const trimmed = String(rawInput || "").trim();
    const hasExplicitPlus = trimmed.startsWith("+");
    let digits = trimmed.replace(/\D/g, "");
    if (!digits) return "";
    const cc = String(countryCode || "").replace(/\D/g, "");
    if (hasExplicitPlus || !cc) {
      return digits.replace(/^0+/, "");
    }
    // Strip national leading 0s (e.g. 09876543210 -> 9876543210)
    digits = digits.replace(/^0+/, "");
    // Avoid double-prefixing if user already pasted full code + number (e.g. 919876543210 with +91 selected),
    // while keeping 10-digit local numbers that start with "91" (e.g. 9123456789 -> 919123456789).
    if (digits.startsWith(cc) && digits.length >= 11 && digits.length >= cc.length + 9) {
      return digits;
    }
    return cc + digits;
  }

  $("waCountryCode").addEventListener("change", () => {
    const cc = $("waCountryCode").value;
    localStorage.setItem("ss_cc", cc);
    $("waPhoneIn").placeholder = cc ? "Número (ej. 88887777)" : "Código + número (ej. 50688887777)";
  });

  $("waGetCodeBtn").addEventListener("click", async () => {
    if (!$("waRiskOk").checked) {
      $("waModalStatus").textContent = "Primero marcá la casilla de que entendés el riesgo.";
      $("waModalStatus").className = "status err";
      return;
    }
    const cc = $("waCountryCode").value;
    const rawPhone = $("waPhoneIn").value.trim();
    const phone = buildFullPairingPhone(cc, rawPhone);
    if (!phone || phone.length < 7 || phone.length > 15) {
      $("waModalStatus").textContent = cc
        ? `Escribí un número válido para +${cc}.`
        : "Escribí tu número completo con código de país (ej. 50688887777).";
      $("waModalStatus").className = "status err";
      return;
    }
    localStorage.setItem("ss_cc", cc);
    localStorage.setItem("ss_phone_local", rawPhone);
    $("waGetCodeBtn").disabled = true;
    $("waCodeBox").classList.add("hidden");
    $("waModalStatus").textContent = `Conectando (+${phone}) y generando el código de 8 caracteres…`;
    $("waModalStatus").className = "status";
    try {
      const res = await nativeCall("requestWaPairingCode", [phone]);
      $("waCodeText").textContent = res.code;
      $("waCodeBox").classList.remove("hidden");
      window.AndroidStudio?.copyToClipboard(res.code.replace("-", ""));
      $("waModalStatus").textContent = "✓ ¡Código copiado! Pegalo en WhatsApp → Dispositivos vinculados → Vincular con número de teléfono.";
      $("waModalStatus").className = "status ok";
    } catch (e) {
      $("waModalStatus").textContent = "Error: " + e.message;
      $("waModalStatus").className = "status err";
    } finally {
      $("waGetCodeBtn").disabled = false;
    }
  });

  $("waCopyCodeBtn").addEventListener("click", () => {
    const code = $("waCodeText").textContent.replace(/[^A-Z0-9]/g, "");
    window.AndroidStudio?.copyToClipboard(code);
    $("waCopyCodeBtn").textContent = "✓ Copiado";
    setTimeout(() => { $("waCopyCodeBtn").textContent = "📋 Copiar código"; }, 1400);
  });

  $("waOpenAppBtn").addEventListener("click", () => window.AndroidStudio?.openWhatsAppApp());

  $("waUnlinkBtn").addEventListener("click", async () => {
    $("waUnlinkBtn").disabled = true;
    try {
      await nativeCall("logoutNativeWa");
      state.waConnected = false;
      state.waPhone = null;
      state.waState = "unlinked";
      $("waCodeBox").classList.add("hidden");
      syncWaUi();
      $("waModalStatus").textContent = "Desvinculado de WhatsApp.";
      $("waModalStatus").className = "status";
    } finally {
      $("waUnlinkBtn").disabled = false;
    }
  });

  // ============================================================ Official Add to WhatsApp Tray (Zero Login)
  async function triggerAddPackToWhatsApp(statusEl, btnEl) {
    if (btnEl) btnEl.disabled = true;
    try {
      const res = await nativeCall("addPackToWhatsApp", [$("packIn").value.trim(), $("authorIn").value.trim()]);
      if (statusEl) {
        statusEl.textContent = "✓ " + (res.message || "¡Agregado a los stickers de WhatsApp!");
        statusEl.className = "status ok";
      }
    } catch (e) {
      if (e.name !== "AbortError" && statusEl) {
        statusEl.textContent = e.message;
        statusEl.className = "status err";
      }
    } finally {
      if (btnEl) btnEl.disabled = false;
    }
  }

  $("addToWaBtn").addEventListener("click", () => triggerAddPackToWhatsApp($("createStatus"), $("addToWaBtn")));
  $("libAddWaBtn").addEventListener("click", () => triggerAddPackToWhatsApp($("libStatus"), $("libAddWaBtn")));

  // ============================================================ Source Tabs
  function setSourceTab(tab) {
    state.sourceTab = tab;
    $("sourceTabs").querySelectorAll("button").forEach((b) => b.classList.toggle("on", b.dataset.src === tab));
    $("viewYoutube").classList.toggle("hidden", tab !== "youtube");
    $("viewDevice").classList.toggle("hidden", tab !== "device");
    $("viewSounds").classList.toggle("hidden", tab !== "sounds");
    if (tab === "sounds" && !$("miList").childNodes.length) doMyInstantsSearch();
  }
  $("sourceTabs").addEventListener("click", (ev) => {
    const btn = ev.target.closest("button[data-src]");
    if (btn) setSourceTab(btn.dataset.src);
  });
  $("quickDeviceBtn").addEventListener("click", () => {
    setSourceTab("device");
    $("pickVideoBtn").click();
  });

  // ============================================================ YouTube Search, Autocomplete & Direct Download
  function setYtStatus(msg, frac = 0, cls = "") {
    $("ytStatus").textContent = msg;
    $("ytStatus").className = "status" + (cls ? " " + cls : "");
    if (frac > 0) {
      $("ytBar").classList.remove("hidden");
      $("ytBarIn").style.width = Math.min(100, Math.round(frac * 100)) + "%";
    } else {
      $("ytBar").classList.add("hidden");
      $("ytBarIn").style.width = "0%";
    }
  }

  function updateYtCollapse() {
    const has = state.ytItems.length > 0;
    $("quickDeviceBtn").classList.toggle("hidden", has || !!state.visualFile);
    if (!has) {
      $("ytCollapsed").classList.add("hidden");
      $("ytResultsWrap").classList.add("hidden");
      return;
    }
    if (state.ytCollapsed && state.visualFile) {
      $("ytCollapsedTitle").textContent = "✓ " + state.loadedTitle;
      $("ytToggleResults").textContent = `Resultados (${state.ytItems.length}) ▾`;
      $("ytCollapsed").classList.remove("hidden");
      $("ytResultsWrap").classList.add("hidden");
    } else {
      if (state.visualFile) {
        $("ytCollapsedTitle").textContent = "✓ " + state.loadedTitle;
        $("ytToggleResults").textContent = "Ocultar ▴";
        $("ytCollapsed").classList.remove("hidden");
      } else {
        $("ytCollapsed").classList.add("hidden");
      }
      $("ytResultsWrap").classList.remove("hidden");
    }
  }

  $("ytToggleResults").addEventListener("click", () => {
    state.ytCollapsed = !state.ytCollapsed;
    updateYtCollapse();
  });

  let acTimer = null;
  function hideAc() {
    clearTimeout(acTimer);
    $("acMenu").classList.add("hidden");
    $("acMenu").textContent = "";
  }

  $("ytInput").addEventListener("input", () => {
    const v = $("ytInput").value.trim();
    $("ytSearchBtn").textContent = looksLikeIgUrl(v) ? "Cargar Reel" : looksLikeYtUrl(v) ? "Cargar" : "Buscar";
    clearTimeout(acTimer);
    if (v.length < 2 || looksLikeYtUrl(v) || looksLikeIgUrl(v)) { hideAc(); return; }
    acTimer = setTimeout(async () => {
      try {
        const res = await nativeCall("suggestYouTube", [v]);
        const list = res.suggestions || [];
        if ($("ytInput").value.trim() !== v || !list.length) { hideAc(); return; }
        $("acMenu").textContent = "";
        for (const s of list) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ac-item";
          b.textContent = "🔍 " + s;
          b.addEventListener("pointerdown", (e) => {
            e.preventDefault();
            $("ytInput").value = s;
            hideAc();
            doYouTubeSearchOrLoad();
          });
          $("acMenu").append(b);
        }
        $("acMenu").classList.remove("hidden");
      } catch { hideAc(); }
    }, 180);
  });
  $("ytInput").addEventListener("blur", () => setTimeout(hideAc, 150));
  $("ytInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); hideAc(); doYouTubeSearchOrLoad(); }
  });

  $("ytFilters").addEventListener("click", (ev) => {
    const btn = ev.target.closest("button[data-filter]");
    if (!btn) return;
    state.ytFilter = btn.dataset.filter;
    $("ytFilters").querySelectorAll("button").forEach((b) => b.classList.toggle("on", b === btn));
    if ($("ytInput").value.trim() && !looksLikeYtUrl($("ytInput").value.trim()) && !looksLikeIgUrl($("ytInput").value.trim())) doYouTubeSearchOrLoad();
  });

  $("ytStarters").addEventListener("click", (ev) => {
    const btn = ev.target.closest("button[data-q]");
    if (!btn) return;
    $("ytInput").value = btn.dataset.q;
    doYouTubeSearchOrLoad();
  });

  function renderYtCards(items, replace) {
    if (replace) {
      $("ytGrid").textContent = "";
      state.ytItems = [];
      state.ytSeen.clear();
    }
    for (const item of items) {
      if (!item.videoId || state.ytSeen.has(item.videoId)) continue;
      state.ytSeen.add(item.videoId);
      state.ytItems.push(item);

      const card = document.createElement("div");
      card.className = "yt-card";
      const tw = document.createElement("div");
      tw.className = "yt-thumb-wrap";
      const img = document.createElement("img");
      img.className = "yt-thumb";
      img.src = item.thumbnail;
      img.loading = "lazy";
      tw.append(img);
      if (item.durationText) {
        const pill = document.createElement("span");
        pill.className = "dur-pill" + (item.isShort ? " short" : "");
        pill.textContent = item.isShort ? "SHORT" : item.durationText;
        tw.append(pill);
      }
      const body = document.createElement("div");
      body.className = "yt-body";
      const ttl = document.createElement("div");
      ttl.className = "yt-title";
      ttl.textContent = item.title;
      const meta = document.createElement("div");
      meta.className = "yt-meta";
      meta.textContent = [item.channel, item.viewsText].filter(Boolean).join(" · ");
      body.append(ttl, meta);
      card.append(tw, body);
      card.addEventListener("click", () => downloadYouTubeItem(item.videoId, item.title, 0, card));
      $("ytGrid").append(card);
    }
    $("ytMoreWrap").classList.toggle("hidden", !state.ytToken);
    $("ytStarters").classList.toggle("hidden", state.ytItems.length > 0);
    state.ytCollapsed = false;
    updateYtCollapse();
  }

  onNativeEvent("downloadStatus", (d) => setYtStatus(d.message || "Preparing…", 0.08));
  onNativeEvent("downloadProgress", (d) => {
    const label = d.title || "video";
    if (d.total > 0) {
      const pct = Math.min(0.98, d.loaded / d.total);
      setYtStatus(`Downloading “${label}”… ${fmtB(d.loaded)} / ${fmtB(d.total)} (${Math.round(pct * 100)}%)`, pct);
    } else {
      setYtStatus(`Downloading “${label}”… ${fmtB(d.loaded)}`, 0.35);
    }
  });

  async function downloadYouTubeItem(videoIdOrUrl, title = "", fallbackStart = 0, cardEl = null) {
    $("ytGrid").querySelectorAll(".yt-card").forEach((c) => c.classList.remove("sel"));
    if (cardEl) cardEl.classList.add("sel");
    $("ytCancelBtn").classList.remove("hidden");
    $("ytSearchBtn").disabled = true;
    setYtStatus(`Cargando ${title ? "“" + title + "”" : "video de YouTube"}…`, 0.05);

    try {
      const res = await nativeCall("downloadYouTube", [videoIdOrUrl, title]);
      setYtStatus("Abriendo el video en el recortador…", 0.99);
      const file = await fetchLocalFile(res.localUrl, res.filename, res.mimeType);
      state.loadedTitle = res.title || file.name;
      state.sourceCacheFileName = res.cacheFileName || null;
      await loadVisualVideo(file, res.startSec || fallbackStart || 0, false);
      state.ytCollapsed = true;
      updateYtCollapse();
      setYtStatus("✓ ¡Cargado! Recortá abajo y tocá Crear sticker.", 0, "ok");
      $("secTrim").scrollIntoView({ behavior: "smooth", block: "start" });
    } catch (e) {
      const cancelled = e && e.name === "AbortError";
      setYtStatus(cancelled ? "Descarga cancelada." : "Error al cargar: " + e.message, 0, cancelled ? "" : "err");
    } finally {
      $("ytCancelBtn").classList.add("hidden");
      $("ytSearchBtn").disabled = false;
    }
  }

  async function downloadInstagramUrl(rawUrl) {
    $("ytGrid").querySelectorAll(".yt-card").forEach((c) => c.classList.remove("sel"));
    $("ytCancelBtn").classList.remove("hidden");
    $("ytSearchBtn").disabled = true;
    setYtStatus("Bajando el Reel de Instagram…", 0.08);

    try {
      const res = await nativeCall("downloadInstagram", [rawUrl]);
      setYtStatus("Abriendo el Reel en el recortador…", 0.99);
      const file = await fetchLocalFile(res.localUrl, res.filename, res.mimeType);
      state.loadedTitle = res.title || file.name;
      state.sourceCacheFileName = res.cacheFileName || null;
      await loadVisualVideo(file, 0, false);
      state.ytCollapsed = true;
      updateYtCollapse();
      setYtStatus("✓ ¡Reel cargado! Recortá abajo y tocá Crear sticker.", 0, "ok");
      $("secTrim").scrollIntoView({ behavior: "smooth", block: "start" });
    } catch (e) {
      const cancelled = e && e.name === "AbortError";
      setYtStatus(cancelled ? "Descarga cancelada." : "Error de Instagram: " + e.message, 0, cancelled ? "" : "err");
    } finally {
      $("ytCancelBtn").classList.add("hidden");
      $("ytSearchBtn").disabled = false;
    }
  }

  $("ytCancelBtn").addEventListener("click", () => window.AndroidStudio?.cancelDownload());

  async function doYouTubeSearchOrLoad() {
    const raw = $("ytInput").value.trim();
    if (!raw) return;
    hideAc();
    if (looksLikeIgUrl(raw)) {
      await downloadInstagramUrl(raw);
      return;
    }
    if (looksLikeYtUrl(raw)) {
      await downloadYouTubeItem(raw, "");
      return;
    }
    state.ytToken = null;
    $("ytSearchBtn").disabled = true;
    setYtStatus(`Buscando “${raw}” en YouTube…`, 0.15);
    try {
      const res = await nativeCall("searchYouTube", [raw, state.ytFilter]);
      state.ytToken = res.continuationToken || null;
      renderYtCards(res.items || [], true);
      const vC = state.ytItems.filter((x) => !x.isShort).length;
      const sC = state.ytItems.filter((x) => x.isShort).length;
      setYtStatus(
        state.ytItems.length
          ? `Encontré ${[vC ? vC + " videos" : "", sC ? sC + " Shorts" : ""].filter(Boolean).join(" + ")}. Tocá uno para cargarlo.`
          : "Sin resultados.",
        0
      );
    } catch (e) {
      setYtStatus("Error al buscar: " + e.message, 0, "err");
    } finally {
      $("ytSearchBtn").disabled = false;
    }
  }

  $("ytSearchBtn").addEventListener("click", doYouTubeSearchOrLoad);
  $("ytMoreBtn").addEventListener("click", async () => {
    if (!state.ytToken) return;
    $("ytMoreBtn").disabled = true;
    $("ytMoreBtn").textContent = "Cargando…";
    try {
      const res = await nativeCall("loadMoreYouTube", [state.ytToken, state.ytFilter]);
      state.ytToken = res.continuationToken || null;
      renderYtCards(res.items || [], false);
    } catch (e) {
      setYtStatus("Error al cargar más: " + e.message, 0, "err");
    } finally {
      $("ytMoreBtn").disabled = false;
      $("ytMoreBtn").textContent = "Cargar más videos";
      $("ytMoreWrap").classList.toggle("hidden", !state.ytToken);
    }
  });

  // ============================================================ MyInstants Meme Soundboard
  async function doMyInstantsSearch() {
    $("miSearchBtn").disabled = true;
    $("miStatus").textContent = "Buscando en MyInstants…";
    $("miStatus").className = "status";
    $("miList").textContent = "";
    try {
      const res = await nativeCall("searchMyInstants", [$("miInput").value.trim()]);
      const items = res.items || [];
      $("miStatus").textContent = items.length ? `Encontré ${items.length} sonidos.` : "No encontré sonidos.";
      for (const item of items) {
        const row = document.createElement("div");
        row.className = "sound-row";
        const nm = document.createElement("span");
        nm.className = "sound-name";
        nm.textContent = item.title;

        const playBtn = document.createElement("button");
        playBtn.type = "button";
        playBtn.className = "sec compact";
        playBtn.textContent = "▶";
        playBtn.addEventListener("click", async () => {
          playBtn.disabled = true;
          try {
            const dl = await nativeCall("downloadMyInstants", [item.audioUrl, item.title]);
            const aud = $("auxAudio");
            aud.src = dl.localUrl;
            await aud.play();
          } catch (e) {
            $("miStatus").textContent = "No se pudo reproducir: " + e.message;
            $("miStatus").className = "status err";
          } finally {
            playBtn.disabled = false;
          }
        });

        const useBtn = document.createElement("button");
        useBtn.type = "button";
        useBtn.className = "act compact";
        useBtn.textContent = "Usar";
        useBtn.addEventListener("click", async () => {
          useBtn.disabled = true;
          try {
            const dl = await nativeCall("downloadMyInstants", [item.audioUrl, item.title]);
            const file = await fetchLocalFile(dl.localUrl, dl.filename, dl.mimeType);
            await loadSeparateAudio(file);
            if (!state.visualFile) {
              setSourceTab("device");
              $("galStatus").textContent = `✓ Sonido “${item.title}” agregado. Ahora elegí un video, imagen o GIF.`;
              $("galStatus").className = "status ok";
            } else {
              $("secTrim").scrollIntoView({ behavior: "smooth" });
            }
          } catch (e) {
            $("miStatus").textContent = "Error: " + e.message;
            $("miStatus").className = "status err";
          } finally {
            useBtn.disabled = false;
          }
        });

        row.append(nm, playBtn, useBtn);
        $("miList").append(row);
      }
    } catch (e) {
      $("miStatus").textContent = "Error al buscar: " + e.message;
      $("miStatus").className = "status err";
    } finally {
      $("miSearchBtn").disabled = false;
    }
  }
  $("miSearchBtn").addEventListener("click", doMyInstantsSearch);
  $("miInput").addEventListener("keydown", (e) => { if (e.key === "Enter") { e.preventDefault(); doMyInstantsSearch(); } });

  // ============================================================ Native Android Device File Picker
  $("pickVideoBtn").addEventListener("click", async () => {
    try {
      const res = await nativeCall("pickLocalMedia", ["video/*"]);
      const file = await fetchLocalFile(res.localUrl, res.filename, res.mimeType);
      state.loadedTitle = file.name.replace(/\.[^.]+$/, "");
      state.sourceCacheFileName = res.cacheFileName || null;
      const keepSeparate = state.audioSeparate && !!state.audioFile && !state.visualFile;
      await loadVisualVideo(file, 0, keepSeparate);
      $("galStatus").textContent = `✓ Cargado “${file.name}”. Recortá abajo y tocá Crear sticker.`;
      $("galStatus").className = "status ok";
      $("secTrim").scrollIntoView({ behavior: "smooth" });
    } catch (e) {
      if (e.name !== "AbortError") { $("galStatus").textContent = "Error: " + e.message; $("galStatus").className = "status err"; }
    }
  });

  $("pickVisualBtn").addEventListener("click", async () => {
    try {
      const res = await nativeCall("pickLocalMedia", ["image/*"]);
      const file = await fetchLocalFile(res.localUrl, res.filename, res.mimeType);
      state.loadedTitle = file.name.replace(/\.[^.]+$/, "");
      state.sourceCacheFileName = null;
      await loadVisualImageOrGif(file);
      $("galStatus").textContent = `✓ Cargado “${file.name}”. Tocá Crear sticker abajo (el audio es opcional).`;
      $("galStatus").className = "status ok";
      $("secTrim").scrollIntoView({ behavior: "smooth" });
    } catch (e) {
      if (e.name !== "AbortError") { $("galStatus").textContent = "Error: " + e.message; $("galStatus").className = "status err"; }
    }
  });

  $("pickAudioBtn").addEventListener("click", async () => {
    try {
      const res = await nativeCall("pickLocalMedia", ["audio/*"]);
      const file = await fetchLocalFile(res.localUrl, res.filename, res.mimeType);
      await loadSeparateAudio(file);
      $("galStatus").textContent = `✓ Audio “${file.name}” agregado.`;
      $("galStatus").className = "status ok";
    } catch (e) {
      if (e.name !== "AbortError") { $("galStatus").textContent = "Error: " + e.message; $("galStatus").className = "status err"; }
    }
  });

  $("changeSoundBtn").addEventListener("click", () => setSourceTab("sounds"));

  // ============================================================ Media Loading & Touch Trimmers
  function clearResult() {
    state.result = null;
    state.resultUrls.forEach((u) => URL.revokeObjectURL(u));
    state.resultUrls = [];
    $("resultBox").classList.add("hidden");
    $("createStatus").textContent = "";
    $("createBtn").textContent = "⚡ Crear sticker";
  }

  function clearCurrentClip() {
    if (state.creating) state.createAbort?.abort();
    stopPlayback();
    clearResult();
    if (state.visualUrl) { URL.revokeObjectURL(state.visualUrl); state.visualUrl = null; }
    if (state.aUrl) { URL.revokeObjectURL(state.aUrl); state.aUrl = null; }
    state.visualKind = null;
    state.visualFile = null;
    state.gifDuration = 0;
    state.audioFile = null;
    state.audioSeparate = false;
    state.aPeaks = null;
    state.sourceCacheFileName = null;
    state.loadedTitle = "";
    state.ytCollapsed = false;
    state.crop = { vw: 0, vh: 0, x: 0, y: 0, w: 0, h: 0, lock: state.crop.lock, hasFrame: false, mediaKey: "" };
    $("vidPlayer").removeAttribute("src");
    $("vidPlayer").load();
    $("vidPlayer").classList.add("hidden");
    $("imgPreview").removeAttribute("src");
    $("imgPreview").classList.add("hidden");
    $("auxAudio").removeAttribute("src");
    $("videoTrimWrap").classList.add("hidden");
    $("sepAudioWrap").classList.add("hidden");
    $("mediaInfo").textContent = "";
    $("ytGrid").querySelectorAll(".yt-card").forEach((c) => c.classList.remove("sel"));
    $("galStatus").textContent = "Elegí un video, imagen o GIF de tu teléfono. No hace falta vincular nada.";
    $("galStatus").className = "status";
    $("ytStatus").textContent = state.ytItems.length
      ? "Clip borrado. Elegí otro video o buscá arriba."
      : "Buscá en YouTube, pegá un enlace de YouTube o de un Reel, o compartilo directo desde YouTube o Instagram.";
    $("ytStatus").className = "status";
    refreshSections();
  }

  function refreshSections() {
    const hasVisual = !!state.visualFile;
    $("secTrim").classList.toggle("hidden", !hasVisual && !state.audioFile);
    $("secFormat").classList.toggle("hidden", !hasVisual);
    // Audio is now optional — any visual (video, GIF, or image) can immediately render & add to WhatsApp!
    $("secCreate").classList.toggle("hidden", !hasVisual);

    const dur = state.visualKind === "video"
      ? (state.vEnd - state.vStart)
      : state.audioSeparate && state.audioFile
        ? (state.aEnd - state.aStart)
        : state.visualKind === "gif" ? state.gifDuration : 2.0;
    $("clipDurBadge").textContent = fmtT(Math.max(0, dur));
    updateYtCollapse();
    if (state.mode === "manual" && hasVisual) {
      const mk = state.visualFile.name + "|" + state.visualFile.size;
      if (!state.crop.hasFrame || state.crop.mediaKey !== mk) syncCropFrame(mk, false);
    }
  }

  async function loadVisualVideo(file, initialStart = 0, separateAudio = false) {
    clearResult();
    stopPlayback();
    const meta = await WAAS.probeVideo(file);
    if (state.visualUrl) URL.revokeObjectURL(state.visualUrl);
    state.visualUrl = URL.createObjectURL(file);
    state.visualKind = "video";
    state.visualFile = file;
    state.audioSeparate = separateAudio;
    if (!separateAudio) {
      state.audioFile = file;
      $("sepAudioWrap").classList.add("hidden");
    }
    state.vDur = meta.duration;
    state.vOffset = meta.offset || 0;
    state.vStart = Math.max(0, Math.min(initialStart, Math.max(0, meta.duration - MIN_LEN)));
    state.vEnd = Math.min(meta.duration, state.vStart + DEFAULT_LEN);
    state.vPh = state.vStart;

    const vid = $("vidPlayer");
    vid.classList.remove("hidden");
    $("imgPreview").classList.add("hidden");
    $("videoTrimWrap").classList.remove("hidden");
    vid.muted = separateAudio;
    vid.src = state.visualUrl;
    vid.addEventListener("loadeddata", () => {
      vid.currentTime = state.vOffset + state.vStart;
      if (state.mode === "manual") syncCropFrame(file.name + "|" + file.size, true);
    }, { once: true });

    $("mediaInfo").textContent = `${file.name} · ${fmtT(meta.duration)} · ${meta.width}×${meta.height}`;
    state.crop.mediaKey = "";
    state.crop.hasFrame = false;
    layoutVideoTrack();
    refreshSections();
  }

  async function loadVisualImageOrGif(file) {
    clearResult();
    stopPlayback();
    if (state.visualUrl) URL.revokeObjectURL(state.visualUrl);
    state.visualUrl = URL.createObjectURL(file);
    state.visualFile = file;
    if (!state.audioSeparate) {
      state.audioFile = null;
      $("sepAudioWrap").classList.add("hidden");
    }

    let animated = false;
    let infoText = "";
    if (WAAS.isAnimationFile(file)) {
      try {
        const g = await WAAS.probeAnimation(file);
        if (g.animated) {
          animated = true;
          state.visualKind = "gif";
          state.gifDuration = Math.min(MAX_STICKER_SEC, g.duration);
          infoText = `${file.name} · GIF ${fmtT(g.duration)} · ${g.width}×${g.height}`;
        }
      } catch { /* fall back to still image */ }
    }
    if (!animated) {
      const m = await WAAS.probeImage(file);
      state.visualKind = "image";
      infoText = `${file.name} · ${m.width}×${m.height}`;
    }

    $("vidPlayer").classList.add("hidden");
    $("videoTrimWrap").classList.add("hidden");
    const img = $("imgPreview");
    img.classList.remove("hidden");
    img.src = state.visualUrl;
    img.onload = () => {
      if (state.mode === "manual") syncCropFrame(file.name + "|" + file.size, true);
    };
    $("mediaInfo").textContent = infoText;
    state.crop.mediaKey = "";
    state.crop.hasFrame = false;
    refreshSections();
  }

  async function loadSeparateAudio(file) {
    clearResult();
    stopPlayback();
    const a = await WAAS.probeAudio(file);
    if (state.aUrl) URL.revokeObjectURL(state.aUrl);
    state.aUrl = URL.createObjectURL(file);
    state.audioFile = file;
    state.audioSeparate = true;
    state.aDur = a.duration;
    state.aStart = 0;
    state.aEnd = Math.min(a.duration, DEFAULT_LEN);
    state.aPh = 0;
    state.aPeaks = a.peaks;
    state.aPeakMax = a.peakMax;

    $("sepAudioWrap").classList.remove("hidden");
    $("sepAudioInfo").textContent = `${file.name} · ${fmtT(a.duration)}`;
    $("auxAudio").src = state.aUrl;
    if (state.visualKind === "video") $("vidPlayer").muted = true;
    layoutAudioTrack();
    drawAudioWave();
    refreshSections();
  }

  function layoutVideoTrack() {
    const d = state.vDur || 1;
    const pct = (x) => Math.max(0, Math.min(100, (x / d) * 100)) + "%";
    $("vSel").style.left = pct(state.vStart);
    $("vSel").style.width = Math.max(0, ((state.vEnd - state.vStart) / d) * 100) + "%";
    $("vHS").style.left = pct(state.vStart);
    $("vHE").style.left = pct(state.vEnd);
    $("vPh").style.left = pct(state.vPh);
    $("vT0").textContent = fmtT(state.vStart);
    $("vCur").textContent = "cursor " + fmtT(state.vPh);
    $("vT1").textContent = fmtT(state.vEnd);
    const clipLen = Math.max(0, state.vEnd - state.vStart);
    $("clipDurBadge").textContent = fmtT(clipLen) + (clipLen > MAX_STICKER_SEC ? " (máx. 10 s)" : "");
  }

  function layoutAudioTrack() {
    const d = state.aDur || 1;
    const pct = (x) => Math.max(0, Math.min(100, (x / d) * 100)) + "%";
    $("aSel").style.left = pct(state.aStart);
    $("aSel").style.width = Math.max(0, ((state.aEnd - state.aStart) / d) * 100) + "%";
    $("aHS").style.left = pct(state.aStart);
    $("aHE").style.left = pct(state.aEnd);
    $("aPh").style.left = pct(state.aPh);
    $("aT0").textContent = fmtT(state.aStart);
    $("aDur").textContent = "clip " + fmtT(state.aEnd - state.aStart);
    $("aT1").textContent = fmtT(state.aEnd);
  }

  function drawAudioWave() {
    const cv = $("aWave");
    const tr = $("aTrack");
    if (!tr.clientWidth || !state.aPeaks) return;
    const dpr = window.devicePixelRatio || 1;
    cv.width = Math.round(tr.clientWidth * dpr);
    cv.height = Math.round(tr.clientHeight * dpr);
    const ctx = cv.getContext("2d");
    ctx.clearRect(0, 0, cv.width, cv.height);
    ctx.fillStyle = "#8696a0";
    const n = state.aPeaks.length, cols = cv.width, mid = cv.height / 2, norm = 1 / (state.aPeakMax || 1);
    for (let x = 0; x < cols; x++) {
      const a = Math.floor((x / cols) * n), b = Math.max(a + 1, Math.floor(((x + 1) / cols) * n));
      let p = 0;
      for (let i = a; i < b && i < n; i++) if (state.aPeaks[i] > p) p = state.aPeaks[i];
      const h = Math.max(1, p * norm * (cv.height - 6));
      ctx.fillRect(x, mid - h / 2, 1, h);
    }
  }

  let vRaf = 0, aRaf = 0;
  function stopPlayback() {
    cancelAnimationFrame(vRaf);
    cancelAnimationFrame(aRaf);
    if (!$("vidPlayer").paused) $("vidPlayer").pause();
    if (!$("auxAudio").paused) $("auxAudio").pause();
    state.vStopAt = null;
    state.aStopAt = null;
    $("vPlayClip").textContent = "▶ Reproducir clip";
  }

  function wireTrack(trackEl, hsEl, heEl, isVideo) {
    let drag = null;
    const apply = (ev) => {
      const r = trackEl.getBoundingClientRect();
      const dur = isVideo ? state.vDur : state.aDur;
      const x = Math.max(0, Math.min(1, (ev.clientX - r.left) / (r.width || 1))) * dur;
      if (isVideo) {
        if (drag === "s") { state.vStart = Math.max(0, Math.min(x, state.vEnd - MIN_LEN)); state.vPh = state.vStart; }
        else if (drag === "e") { state.vEnd = Math.min(dur, Math.max(x, state.vStart + MIN_LEN)); state.vPh = Math.max(state.vStart, state.vEnd - 0.03); }
        else { state.vPh = x; }
        $("vidPlayer").currentTime = state.vOffset + state.vPh;
        layoutVideoTrack();
      } else {
        if (drag === "s") { state.aStart = Math.max(0, Math.min(x, state.aEnd - MIN_LEN)); state.aPh = state.aStart; }
        else if (drag === "e") { state.aEnd = Math.min(dur, Math.max(x, state.aStart + MIN_LEN)); state.aPh = state.aEnd; }
        else { state.aPh = x; }
        layoutAudioTrack();
      }
      clearResult();
    };
    trackEl.addEventListener("pointerdown", (ev) => {
      if ((isVideo ? !state.vDur : !state.aDur) || state.creating) return;
      drag = ev.target === hsEl ? "s" : ev.target === heEl ? "e" : "p";
      try { trackEl.setPointerCapture(ev.pointerId); } catch {}
      stopPlayback();
      apply(ev);
    });
    trackEl.addEventListener("pointermove", (ev) => { if (drag) apply(ev); });
    const end = () => { drag = null; };
    trackEl.addEventListener("pointerup", end);
    trackEl.addEventListener("pointercancel", end);
  }
  wireTrack($("vTrack"), $("vHS"), $("vHE"), true);
  wireTrack($("aTrack"), $("aHS"), $("aHE"), false);

  $("vidPlayer").addEventListener("seeked", () => {
    if (state.mode === "manual" && state.visualFile) syncCropFrame(state.visualFile.name + "|" + state.visualFile.size, false);
  });

  function toggleVideoClipPlay() {
    const vid = $("vidPlayer");
    if (!vid.paused) { stopPlayback(); return; }
    stopPlayback();
    state.vStopAt = state.vEnd;
    vid.currentTime = state.vOffset + state.vStart;
    $("vPlayClip").textContent = "⏸ Pausa";
    vid.play().then(() => {
      const tick = () => {
        state.vPh = Math.max(0, vid.currentTime - state.vOffset);
        layoutVideoTrack();
        if (state.vStopAt != null && vid.currentTime >= state.vOffset + state.vStopAt) { stopPlayback(); return; }
        if (!vid.paused) vRaf = requestAnimationFrame(tick);
      };
      vRaf = requestAnimationFrame(tick);
    }).catch(() => stopPlayback());
  }

  $("vPlayClip").addEventListener("click", toggleVideoClipPlay);
  $("vidPlayer").addEventListener("click", toggleVideoClipPlay);

  $("vSetStart").addEventListener("click", () => {
    state.vStart = Math.max(0, Math.min(state.vPh, state.vEnd - MIN_LEN));
    layoutVideoTrack();
    clearResult();
  });
  $("vSetEnd").addEventListener("click", () => {
    state.vEnd = Math.min(state.vDur, Math.max(state.vPh, state.vStart + MIN_LEN));
    layoutVideoTrack();
    clearResult();
  });

  document.querySelectorAll(".snap-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      if (!state.vDur) return;
      const sec = Number(btn.dataset.sec);
      state.vEnd = Math.min(state.vDur, state.vStart + sec);
      layoutVideoTrack();
      clearResult();
    });
  });

  $("aPlayClip").addEventListener("click", () => {
    const aud = $("auxAudio");
    if (!aud.paused) { stopPlayback(); return; }
    stopPlayback();
    aud.src = state.aUrl;
    state.aStopAt = state.aEnd;
    aud.currentTime = state.aStart;
    aud.play().then(() => {
      const tick = () => {
        state.aPh = aud.currentTime;
        layoutAudioTrack();
        if (state.aStopAt != null && aud.currentTime >= state.aStopAt) { stopPlayback(); return; }
        if (!aud.paused) aRaf = requestAnimationFrame(tick);
      };
      aRaf = requestAnimationFrame(tick);
    }).catch(() => {});
  });

  // ============================================================ Framing & Touch Manual Cropper
  function getNormalizedCrop() {
    const c = state.crop;
    if (state.mode !== "manual" || !c.vw || !c.vh || !c.w || !c.h) return null;
    return {
      x: +(c.x / c.vw).toFixed(4),
      y: +(c.y / c.vh).toFixed(4),
      w: +(c.w / c.vw).toFixed(4),
      h: +(c.h / c.vh).toFixed(4),
    };
  }

  function layoutCropBox() {
    const c = state.crop;
    if (!c.vw || !c.vh) return;
    const box = $("cropBox");
    box.style.left = (c.x / c.vw) * 100 + "%";
    box.style.top = (c.y / c.vh) * 100 + "%";
    box.style.width = (c.w / c.vw) * 100 + "%";
    box.style.height = (c.h / c.vh) * 100 + "%";
    $("cropDim").textContent = `${Math.round(c.w)} × ${Math.round(c.h)} px${c.lock ? " (1:1)" : ""}`;

    const pcv = $("cropPreview");
    const pctx = pcv.getContext("2d");
    pctx.clearRect(0, 0, pcv.width, pcv.height);
    if (c.hasFrame && WAAS._internals?.drawFrame) {
      WAAS._internals.drawFrame(pctx, $("cropFrame"), "manual", pcv.width, getNormalizedCrop());
    }
  }

  function resetCropBox() {
    const c = state.crop;
    if (!c.vw || !c.vh) return;
    if (c.lock) {
      const side = Math.min(c.vw, c.vh);
      c.w = side; c.h = side;
      c.x = (c.vw - side) / 2;
      c.y = (c.vh - side) / 2;
    } else {
      c.x = 0; c.y = 0; c.w = c.vw; c.h = c.vh;
    }
    layoutCropBox();
  }

  function syncCropFrame(mediaKey, forceReset) {
    const src = state.visualKind === "video" ? $("vidPlayer") : $("imgPreview");
    if (!src) return;
    const vw = src.videoWidth || src.naturalWidth || 0;
    const vh = src.videoHeight || src.naturalHeight || 0;
    if (!vw || !vh) return;

    const c = state.crop;
    const isNew = forceReset || mediaKey !== c.mediaKey || vw !== c.vw || vh !== c.vh;
    c.vw = vw; c.vh = vh; c.mediaKey = mediaKey;

    const maxW = Math.min(window.innerWidth - 64, 380);
    const maxH = 230;
    const scale = Math.min(maxW / vw, maxH / vh, 1);
    $("cropStage").style.width = Math.max(120, Math.round(vw * scale)) + "px";
    $("cropStage").style.height = Math.max(90, Math.round(vh * scale)) + "px";

    const cv = $("cropFrame");
    cv.width = vw; cv.height = vh;
    const ctx = cv.getContext("2d");
    ctx.clearRect(0, 0, vw, vh);
    try { ctx.drawImage(src, 0, 0, vw, vh); c.hasFrame = true; } catch { c.hasFrame = false; }

    $("cropGrab").classList.toggle("hidden", state.visualKind !== "video");
    if (isNew || c.w <= 0 || c.h <= 0) resetCropBox();
    else layoutCropBox();
  }

  $("frameSeg").addEventListener("click", (ev) => {
    const btn = ev.target.closest("button[data-mode]");
    if (!btn) return;
    state.mode = btn.dataset.mode;
    $("frameSeg").querySelectorAll("button").forEach((b) => b.classList.toggle("on", b === btn));
    $("cropPanel").classList.toggle("hidden", state.mode !== "manual");
    if (state.mode === "manual" && state.visualFile) {
      syncCropFrame(state.visualFile.name + "|" + state.visualFile.size, false);
    }
    clearResult();
  });

  let cDrag = null;
  $("cropBox").addEventListener("pointerdown", (ev) => {
    const c = state.crop;
    if (!c.vw || !c.vh || state.creating) return;
    ev.preventDefault();
    const hnd = ev.target?.getAttribute?.("data-h") || "move";
    const r = $("cropStage").getBoundingClientRect();
    cDrag = { hnd, sx: ev.clientX, sy: ev.clientY, rw: r.width || 1, rh: r.height || 1, ox: c.x, oy: c.y, ow: c.w, oh: c.h };
    try { $("cropBox").setPointerCapture(ev.pointerId); } catch {}
  });
  $("cropBox").addEventListener("pointermove", (ev) => {
    if (!cDrag) return;
    const c = state.crop;
    const dx = ((ev.clientX - cDrag.sx) / cDrag.rw) * c.vw;
    const dy = ((ev.clientY - cDrag.sy) / cDrag.rh) * c.vh;
    const min = Math.max(20, Math.floor(Math.min(c.vw, c.vh) * 0.15));

    if (cDrag.hnd === "move") {
      c.x = Math.max(0, Math.min(c.vw - cDrag.ow, cDrag.ox + dx));
      c.y = Math.max(0, Math.min(c.vh - cDrag.oh, cDrag.oy + dy));
      layoutCropBox();
      return;
    }

    if (c.lock) {
      let ax = cDrag.ox, ay = cDrag.oy, dirX = 1, dirY = 1, raw = cDrag.ow;
      if (cDrag.hnd === "se") { ax = cDrag.ox; ay = cDrag.oy; dirX = 1; dirY = 1; raw = Math.max(cDrag.ow + dx, cDrag.oh + dy); }
      else if (cDrag.hnd === "sw") { ax = cDrag.ox + cDrag.ow; ay = cDrag.oy; dirX = -1; dirY = 1; raw = Math.max(cDrag.ow - dx, cDrag.oh + dy); }
      else if (cDrag.hnd === "ne") { ax = cDrag.ox; ay = cDrag.oy + cDrag.oh; dirX = 1; dirY = -1; raw = Math.max(cDrag.ow + dx, cDrag.oh - dy); }
      else if (cDrag.hnd === "nw") { ax = cDrag.ox + cDrag.ow; ay = cDrag.oy + cDrag.oh; dirX = -1; dirY = -1; raw = Math.max(cDrag.ow - dx, cDrag.oh - dy); }

      const maxSide = Math.max(min, Math.min(dirX === 1 ? c.vw - ax : ax, dirY === 1 ? c.vh - ay : ay));
      const side = Math.max(min, Math.min(maxSide, raw));
      c.w = side; c.h = side;
      c.x = dirX === 1 ? ax : ax - side;
      c.y = dirY === 1 ? ay : ay - side;
      layoutCropBox();
      return;
    }

    let left = cDrag.ox, top = cDrag.oy, right = cDrag.ox + cDrag.ow, bottom = cDrag.oy + cDrag.oh;
    if (cDrag.hnd.includes("w")) left = Math.max(0, Math.min(right - min, cDrag.ox + dx));
    if (cDrag.hnd.includes("e")) right = Math.min(c.vw, Math.max(left + min, cDrag.ox + cDrag.ow + dx));
    if (cDrag.hnd.includes("n")) top = Math.max(0, Math.min(bottom - min, cDrag.oy + dy));
    if (cDrag.hnd.includes("s")) bottom = Math.min(c.vh, Math.max(top + min, cDrag.oy + cDrag.oh + dy));
    c.x = left; c.y = top; c.w = right - left; c.h = bottom - top;
    layoutCropBox();
  });
  const endCropDrag = () => { if (cDrag) { cDrag = null; clearResult(); } };
  $("cropBox").addEventListener("pointerup", endCropDrag);
  $("cropBox").addEventListener("pointercancel", endCropDrag);

  $("cropLock").addEventListener("change", () => {
    const c = state.crop;
    c.lock = $("cropLock").checked;
    if (c.lock && c.vw && c.vh) {
      const side = Math.min(c.w, c.h);
      c.x = Math.max(0, Math.min(c.vw - side, c.x + (c.w - side) / 2));
      c.y = Math.max(0, Math.min(c.vh - side, c.y + (c.h - side) / 2));
      c.w = side; c.h = side;
    }
    layoutCropBox();
    clearResult();
  });
  $("cropCenter").addEventListener("click", () => {
    const c = state.crop;
    if (!c.vw || !c.vh) return;
    c.x = (c.vw - c.w) / 2;
    c.y = (c.vh - c.h) / 2;
    layoutCropBox();
    clearResult();
  });
  $("cropReset").addEventListener("click", () => { resetCropBox(); clearResult(); });
  $("cropGrab").addEventListener("click", () => {
    if (state.visualFile) syncCropFrame(state.visualFile.name + "|" + state.visualFile.size, false);
  });

  // ============================================================ Render, Auto-Save & Zero-Login Export
  function setCreateStatus(msg, frac = 0, cls = "") {
    $("createStatus").textContent = msg;
    $("createStatus").className = "status" + (cls ? " " + cls : "");
    if (frac > 0) {
      $("createBar").classList.remove("hidden");
      $("createBarIn").style.width = Math.min(100, Math.round(frac * 100)) + "%";
    } else {
      $("createBar").classList.add("hidden");
      $("createBarIn").style.width = "0%";
    }
  }

  $("createBtn").addEventListener("click", async () => {
    if (state.creating || !state.visualFile) return;
    stopPlayback();
    clearResult();
    state.creating = true;
    const ac = new AbortController();
    state.createAbort = ac;
    $("createBtn").disabled = true;
    $("cancelCreateBtn").classList.remove("hidden");
    setCreateStatus("Leyendo cuadros…", 0.05);

    try {
      const clipDur = Math.min(MAX_STICKER_SEC, Math.max(MIN_LEN, state.vEnd - state.vStart));
      const visual = state.visualKind === "image"
        ? { kind: "image", file: state.visualFile }
        : state.visualKind === "gif"
          ? { kind: "gif", file: state.visualFile, start: 0, dur: Math.min(MAX_STICKER_SEC, state.gifDuration) }
          : { kind: "video", file: state.visualFile, start: state.vStart, dur: clipDur };

      const audio = state.audioSeparate && state.audioFile
        ? { file: state.audioFile, start: state.aStart, dur: Math.min(MAX_STICKER_SEC, state.aEnd - state.aStart) }
        : state.visualKind === "video"
          ? { file: state.visualFile, start: state.vStart, dur: clipDur }
          : null;

      const an = await WAAS.analyze({
        visual,
        audio,
        fit: "repetir",
        mode: state.mode,
        crop: getNormalizedCrop(),
        signal: ac.signal,
        onProgress: (txt, frac) => setCreateStatus(txt, frac * 0.45),
      });

      let res;
      try {
        if (!an.auto) throw new Error("El clip pasa el límite de 1 MB de WhatsApp. Acortalo a 3–8 segundos.");
        res = await WAAS.create(an, {
          side: an.auto.side,
          fps: an.auto.fps,
          audio,
          packName: $("packIn").value,
          publisher: $("authorIn").value,
          signal: ac.signal,
          onProgress: (txt, frac) => setCreateStatus(txt, 0.45 + frac * 0.55),
        });
      } finally {
        WAAS.release(an);
      }

      state.result = res;
      const u1 = URL.createObjectURL(res.webp);
      const u2 = res.ogg ? URL.createObjectURL(res.ogg) : null;
      state.resultUrls.push(u1);
      if (u2) state.resultUrls.push(u2);

      $("resImg").src = u1;
      $("resSoundBadge").classList.toggle("hidden", !u2);
      $("previewTogetherBtn").textContent = u2 ? "▶ Ver con sonido" : "↻ Repetir sticker";
      const i = res.info;
      $("resInfo").textContent = `${fmtT(i.duracion)} · ${i.lado}×${i.lado}${i.fps ? " · " + i.fps + "fps" : ""} · ${fmtB(i.webpBytes)}`;

      const hasVideoClip = state.visualKind === "video" && !!state.sourceCacheFileName;
      $("videoExportRow").classList.toggle("hidden", !hasVideoClip);
      if (state.waConnected) ux?.refreshRecentChats();
      $("resultBox").classList.remove("hidden");
      $("createBtn").textContent = "↻ Volver a crear";

      // Auto-save to local sticker pack before enabling Add to WhatsApp
      const webpB64 = await blobToBase64(res.webp);
      const oggB64 = res.ogg ? await blobToBase64(res.ogg) : "";
      await nativeCall("saveSticker", [
        state.loadedTitle || "Sticker con sonido",
        webpB64,
        oggB64,
        JSON.stringify(res.info),
        $("packIn").value.trim(),
        $("authorIn").value.trim(),
      ]);

      setCreateStatus("✓ ¡Sticker listo! Compartilo abajo, o usá el envío directo si vinculaste WhatsApp.", 0, "ok");
      $("resultBox").scrollIntoView({ behavior: "smooth", block: "nearest" });
    } catch (e) {
      const cancelled = e && e.name === "AbortError";
      setCreateStatus(cancelled ? "Cancelled." : "Error: " + e.message, 0, cancelled ? "" : "err");
    } finally {
      state.creating = false;
      state.createAbort = null;
      $("createBtn").disabled = false;
      $("cancelCreateBtn").classList.add("hidden");
    }
  });

  $("cancelCreateBtn").addEventListener("click", () => state.createAbort?.abort());

  function playRenderedPreview() {
    if (!state.result) return;
    const u = $("resImg").src;
    $("resImg").src = "";
    $("resImg").src = u;
    if (state.resultUrls.length >= 2) {
      const aud = $("auxAudio");
      aud.src = state.resultUrls[1];
      aud.currentTime = 0;
      aud.play().catch(() => {});
    }
  }
  $("previewTogetherBtn").addEventListener("click", playRenderedPreview);
  $("resPreviewTap").addEventListener("click", playRenderedPreview);

  async function sendCurrentAudioSticker(target) {
    if (!state.result) return;
    if (!state.waConnected) {
      openWaModal();
      return;
    }
    $("sendAudioWaBtn").disabled = true;
    $("sendAudioTargetBtn").disabled = true;
    setCreateStatus("Subiendo y enviando el sticker con sonido 🔊…", 0.55);
    try {
      const webpB64 = await blobToBase64(state.result.webp);
      const oggB64 = state.result.ogg ? await blobToBase64(state.result.ogg) : "";
      const res = await nativeCall("sendNativeAudioSticker", [
        target || "self",
        webpB64,
        oggB64,
        JSON.stringify(state.result.info),
      ]);
      setCreateStatus(`✓ ¡Sticker con sonido enviado a ${res.sentTo || "WhatsApp"}! Abrí WhatsApp para verlo y reenviarlo.`, 0, "ok");
    } catch (e) {
      setCreateStatus("Error al enviar: " + e.message, 0, "err");
    } finally {
      $("sendAudioWaBtn").disabled = false;
      $("sendAudioTargetBtn").disabled = false;
    }
  }

  $("sendAudioWaBtn").addEventListener("click", () => sendCurrentAudioSticker("self"));
  $("sendAudioTargetBtn").addEventListener("click", () => {
    const t = $("waTargetIn").value.trim() || "self";
    sendCurrentAudioSticker(t);
  });

  $("shareWebpBtn").addEventListener("click", async () => {
    if (!state.result) return;
    $("shareWebpBtn").disabled = true;
    try {
      const webpB64 = await blobToBase64(state.result.webp);
      await nativeCall("shareStickerWebp", [webpB64, state.loadedTitle || "soundsticker"]);
    } catch (e) {
      setCreateStatus("Error al compartir: " + e.message, 0, "err");
    } finally {
      $("shareWebpBtn").disabled = false;
    }
  });

  $("shareClipBtn").addEventListener("click", async () => {
    if (!state.sourceCacheFileName) return;
    $("shareClipBtn").disabled = true;
    setCreateStatus("Recortando el clip con sonido…", 0.5);
    try {
      await nativeCall("shareTrimmedClip", [
        state.sourceCacheFileName,
        state.vOffset + state.vStart,
        state.vOffset + state.vEnd,
        state.loadedTitle || "soundsticker-clip",
      ]);
      setCreateStatus("✓ Elegí el chat de WhatsApp o la app.", 0, "ok");
    } catch (e) {
      setCreateStatus("Error al compartir el clip: " + e.message, 0, "err");
    } finally {
      $("shareClipBtn").disabled = false;
    }
  });

  $("saveGalleryBtn").addEventListener("click", async () => {
    if (!state.sourceCacheFileName) return;
    $("saveGalleryBtn").disabled = true;
    setCreateStatus("Guardando el video en la galería…", 0.5);
    try {
      const res = await nativeCall("saveClipToGallery", [
        state.sourceCacheFileName,
        state.vOffset + state.vStart,
        state.vOffset + state.vEnd,
        state.loadedTitle || "SoundSticker",
      ]);
      setCreateStatus(`✓ Guardado en la galería (${res.folder}/${res.savedName})`, 0, "ok");
    } catch (e) {
      setCreateStatus("Error al guardar: " + e.message, 0, "err");
    } finally {
      $("saveGalleryBtn").disabled = false;
    }
  });

  // ============================================================ Saved Stickers Library
  async function loadLibrary() {
    $("libStatus").textContent = "Cargando tus stickers…";
    $("libStatus").className = "status";
    $("libGrid").textContent = "";
    try {
      const res = await nativeCall("listStickers");
      const items = res.stickers || [];
      if (!items.length) {
        $("libStatus").textContent = "Todavía no hay stickers. Creá uno en la pestaña Crear.";
        return;
      }
      $("libStatus").textContent = `${items.length} sticker${items.length === 1 ? "" : "s"} en "${res.packName || "Sticker WOW"}". Tocá uno para oírlo.`;
      for (const item of items) {
        const card = document.createElement("div");
        card.className = "lib-card";

        const imgWrap = document.createElement("div");
        imgWrap.className = "lib-img-wrap";
        const img = document.createElement("img");
        img.className = "lib-img";
        img.src = item.webpUrl;
        img.alt = item.name;
        imgWrap.append(img);
        if (item.oggUrl) {
          const badge = document.createElement("span");
          badge.className = "play-badge";
          badge.textContent = "🔊";
          imgWrap.append(badge);
        }
        imgWrap.addEventListener("click", () => {
          const u = img.src;
          img.src = "";
          img.src = u;
          if (item.oggUrl) {
            const aud = $("auxAudio");
            aud.src = item.oggUrl;
            aud.currentTime = 0;
            aud.play().catch(() => {});
          }
        });

        const nm = document.createElement("div");
        nm.className = "lib-name";
        nm.textContent = item.name;

        const btns = document.createElement("div");
        btns.className = "lib-btns";

        const sendWaBtn = document.createElement("button");
        sendWaBtn.type = "button";
        sendWaBtn.className = "act grow";
        sendWaBtn.textContent = "🔊 Enviar";
        sendWaBtn.addEventListener("click", async () => {
          if (!state.waConnected) { openWaModal(); return; }
          sendWaBtn.disabled = true;
          sendWaBtn.textContent = "Enviando…";
          try {
            const target = $("libTargetSel")?.value || "self";
            const r = await nativeCall("sendSavedNativeAudioSticker", [item.id, target]);
            $("libStatus").textContent = `✓ Sticker “${item.name}” enviado a ${r.sentTo || "mi chat"}`;
            $("libStatus").className = "status ok";
          } catch (e) {
            $("libStatus").textContent = "Error al enviar: " + e.message;
            $("libStatus").className = "status err";
          } finally {
            sendWaBtn.disabled = false;
            sendWaBtn.textContent = "🔊 Enviar";
          }
        });

        const shareBtn = document.createElement("button");
        shareBtn.type = "button";
        shareBtn.className = "sec";
        shareBtn.textContent = "📤";
        shareBtn.title = "Share .webp";
        shareBtn.addEventListener("click", async () => {
          await nativeCall("shareSavedSticker", [item.id, "webp"]).catch((e) => {
            $("libStatus").textContent = "Error al compartir: " + e.message;
            $("libStatus").className = "status err";
          });
        });

        const delBtn = document.createElement("button");
        delBtn.type = "button";
        delBtn.className = "sec";
        delBtn.textContent = "🗑";
        delBtn.addEventListener("click", async () => {
          await nativeCall("deleteSticker", [item.id]).catch(() => {});
          loadLibrary();
        });

        btns.append(sendWaBtn, shareBtn, delBtn);
        card.append(imgWrap, nm, btns);
        $("libGrid").append(card);
      }
    } catch (e) {
      $("libStatus").textContent = "Error al cargar la biblioteca: " + e.message;
      $("libStatus").className = "status err";
    }
  }

  // ============================================================ Native Navigation & Android Share Events
  onNativeEvent("switchSection", (d) => {
    stopPlayback();
    const sec = d.section || "create";
    $("sectionCreate").classList.toggle("hidden", sec !== "create");
    $("sectionLibrary").classList.toggle("hidden", sec !== "library");
    if (sec === "library") {
      ux?.refreshRecentChats();
      loadLibrary();
    }
  });

  onNativeEvent("sharedYouTubeUrl", (d) => {
    setSourceTab("youtube");
    $("ytInput").value = d.url || "";
    downloadYouTubeItem(d.videoId || d.url, "", d.startSec || 0);
  });

  onNativeEvent("sharedInstagramUrl", (d) => {
    setSourceTab("youtube");
    $("ytInput").value = d.url || "";
    $("ytSearchBtn").textContent = "Cargar Reel";
    downloadInstagramUrl(d.url || "");
  });

  onNativeEvent("sharedLocalMedia", async (d) => {
    try {
      const file = await fetchLocalFile(d.localUrl, d.filename, d.mimeType);
      state.loadedTitle = file.name.replace(/\.[^.]+$/, "");
      state.sourceCacheFileName = d.cacheFileName || null;
      setSourceTab("device");
      if ((d.mimeType || "").startsWith("video/")) {
        await loadVisualVideo(file, 0, false);
      } else {
        await loadVisualImageOrGif(file);
      }
      $("secTrim").scrollIntoView({ behavior: "smooth" });
    } catch (e) {
      setSourceTab("device");
      $("galStatus").textContent = "No se pudo cargar el archivo compartido: " + e.message;
      $("galStatus").className = "status err";
    }
  });

  const ux = window.SoundStickerUx?.init({
    $,
    nativeCall,
    getWaConnected: () => state.waConnected,
    getWaPhone: () => state.waPhone,
    onClearClip: clearCurrentClip,
    onConfirmPaste: (info) => {
      $("ytInput").value = info.text;
      const v = info.text.trim();
      $("ytSearchBtn").textContent = looksLikeIgUrl(v) ? "Cargar Reel" : looksLikeYtUrl(v) ? "Cargar" : "Buscar";
      if (info.kind === "youtube" || info.kind === "instagram") {
        doYouTubeSearchOrLoad();
      } else {
        $("ytInput").focus();
      }
    },
  });

  // Boot
  syncWaUi();
  refreshNativeWaStatus();
  setInterval(refreshNativeWaStatus, 6000);
  window.AndroidStudio?.notifyStudioReady();
})();
