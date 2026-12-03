// SoundSticker Android — Modular Studio UX helpers (Vista del portapapeles, Recent WA chats, Clear clip).
(() => {
  const PHONE_RE = /^[1-9][0-9]{6,14}$/;
  const YT_URL_RE = /(?:youtube\.com\/(?:watch\?|shorts\/|embed\/|live\/)|youtu\.be\/)/i;
  const IG_URL_RE = /(?:instagram\.com|instagr\.am)\/(?:[^/\s]+\/)?(?:reel|reels|p|tv|share)\//i;
  const MAX_PREVIEW_LEN = 120;

  function normalizeWaChats(chats, ownPhone) {
    if (!Array.isArray(chats)) return [];
    const ownDigits = String(ownPhone || "").replace(/\D/g, "");
    const seen = new Set();
    const out = [];
    for (const item of chats) {
      if (!item || item.isGroup) continue;
      const rawId = String(item.id || "").trim();
      if (!rawId.toLowerCase().endsWith("@s.whatsapp.net")) continue;
      const target = rawId.split("@")[0].split(":")[0].replace(/\D/g, "");
      if (!PHONE_RE.test(target)) continue;
      if (ownDigits && target === ownDigits) continue;
      if (seen.has(target)) continue;
      seen.add(target);
      const rawName = String(item.name || "").trim();
      const label = rawName && rawName !== target ? rawName : "+" + target;
      out.push({ target, label });
      if (out.length >= 12) break;
    }
    return out;
  }

  function classifyPastePreview(raw) {
    const text = String(raw || "").trim();
    if (!text) {
      return { kind: "empty", text: "", preview: "", badge: "", actionLabel: "" };
    }
    const singleLine = text.replace(/\s+/g, " ");
    const preview = singleLine.length > MAX_PREVIEW_LEN
      ? singleLine.slice(0, MAX_PREVIEW_LEN - 1) + "…"
      : singleLine;

    if (IG_URL_RE.test(text)) {
      return { kind: "instagram", text, preview, badge: "Reel de Instagram", actionLabel: "Pegar y cargar" };
    }
    if (YT_URL_RE.test(text)) {
      return { kind: "youtube", text, preview, badge: "Enlace de YouTube", actionLabel: "Pegar y cargar" };
    }
    return { kind: "text", text, preview, badge: "Texto", actionLabel: "Pegar y buscar" };
  }

  function init(deps) {
    const { $, nativeCall, onConfirmPaste, onClearClip, getWaConnected, getWaPhone } = deps;
    let pendingPaste = null;
    let recentChats = [];

    function hidePastePreview() {
      pendingPaste = null;
      const box = $("pastePreviewBox");
      if (box) box.classList.add("hidden");
    }

    function showPastePreview(info) {
      pendingPaste = info;
      const badge = $("pastePreviewBadge");
      badge.textContent = info.badge;
      badge.className = "paste-badge" + (info.kind === "text" ? " warn" : " link");
      $("pastePreviewText").textContent = info.preview;
      $("pasteConfirmBtn").textContent = info.actionLabel;
      $("pastePreviewBox").classList.remove("hidden");
    }

    $("ytPasteBtn")?.addEventListener("click", async () => {
      try {
        const res = await nativeCall("readClipboardText");
        const info = classifyPastePreview(res.text);
        if (info.kind === "empty") {
          hidePastePreview();
          $("ytStatus").textContent = "El portapapeles está vacío.";
          $("ytStatus").className = "status";
          return;
        }
        showPastePreview(info);
      } catch (e) {
        $("ytStatus").textContent = "Portapapeles no disponible: " + e.message;
        $("ytStatus").className = "status err";
      }
    });

    $("pasteCancelBtn")?.addEventListener("click", hidePastePreview);
    $("pasteConfirmBtn")?.addEventListener("click", () => {
      if (!pendingPaste) return;
      const confirmed = pendingPaste;
      hidePastePreview();
      onConfirmPaste(confirmed);
    });
    $("ytInput")?.addEventListener("input", hidePastePreview);
    $("clearClipBtn")?.addEventListener("click", () => {
      hidePastePreview();
      onClearClip();
    });

    function renderTargetChips() {
      const wrap = $("waTargetChips");
      const connected = !!getWaConnected();
      if (!wrap) return;
      if (!connected || !recentChats.length) {
        wrap.classList.add("hidden");
        wrap.textContent = "";
        return;
      }
      const cur = ($("waTargetIn")?.value || "").trim().replace(/[^\d]/g, "");
      wrap.textContent = "";

      const selfBtn = document.createElement("button");
      selfBtn.type = "button";
      selfBtn.className = "chip" + (!cur ? " on" : "");
      selfBtn.textContent = "You (Self)";
      selfBtn.addEventListener("click", () => {
        $("waTargetIn").value = "";
        renderTargetChips();
      });
      wrap.append(selfBtn);

      for (const chat of recentChats.slice(0, 8)) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "chip" + (cur === chat.target ? " on" : "");
        btn.textContent = chat.label;
        btn.title = "+" + chat.target;
        btn.addEventListener("click", () => {
          $("waTargetIn").value = chat.target;
          renderTargetChips();
        });
        wrap.append(btn);
      }
      wrap.classList.remove("hidden");
    }

    function renderLibraryTargetSelect() {
      const row = $("libTargetRow");
      const sel = $("libTargetSel");
      if (!row || !sel) return;
      const connected = !!getWaConnected();
      row.classList.toggle("hidden", !connected);
      if (!connected) return;

      const prev = sel.value || "self";
      sel.textContent = "";
      const selfOpt = document.createElement("option");
      selfOpt.value = "self";
      selfOpt.textContent = "Yo (mi chat)";
      sel.append(selfOpt);

      for (const chat of recentChats) {
        const opt = document.createElement("option");
        opt.value = chat.target;
        opt.textContent = chat.label.includes(chat.target)
          ? chat.label
          : `${chat.label} (+${chat.target})`;
        sel.append(opt);
      }
      if ([...sel.options].some((o) => o.value === prev)) {
        sel.value = prev;
      }
    }

    $("waTargetIn")?.addEventListener("input", renderTargetChips);

    async function refreshRecentChats() {
      if (!getWaConnected()) {
        recentChats = [];
        renderTargetChips();
        renderLibraryTargetSelect();
        return;
      }
      try {
        const res = await nativeCall("getNativeWaChats");
        recentChats = normalizeWaChats(res.chats, getWaPhone());
      } catch {
        // Keep previously loaded chats if a transient poll fails
      }
      renderTargetChips();
      renderLibraryTargetSelect();
    }

    return {
      refreshRecentChats,
      syncUi: () => {
        renderTargetChips();
        renderLibraryTargetSelect();
      },
      hidePastePreview,
    };
  }

  window.SoundStickerUx = { normalizeWaChats, classifyPastePreview, init };
})();
