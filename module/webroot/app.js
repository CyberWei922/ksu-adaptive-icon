(() => {
  const DATA_DIR = "/data/adb/ksu_adaptive_icon";
  const CONFIG_PATH = `${DATA_DIR}/config.json`;
  const SCOPE_PATH = `${DATA_DIR}/scope.txt`;
  const REFRESH_SCRIPT = "/data/adb/modules/ksu_adaptive_icon/bin/refresh_icons.sh";

  const MIN_SCALE = 0.65;
  const MAX_SCALE = 1.30;
  const SCALE_STEP = 0.02;

  const TRASH_SVG = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg>`;
  const PLUS_SVG = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>`;

  let config = {
    version: 1,
    enabled: true,
    enableFullBleed: true,
    enableWhitePlate: true,
    enableFakeAdaptiveFix: true,
    enableAdaptiveBg: true,
    defaultFullBleedScale: 1.0,
    defaultWhitePlateScale: 1.0,
    extraScopes: [],
    overrides: {}
  };

  let savedScales = {};
  let detectedApps = [];
  let activeGroup = "modify"; // "modify" | "keep"
  let searchQuery = "";
  let iconCacheBust = Date.now();
  let cbCounter = 0;

  // Enable edge-to-edge status bar immersion in KernelSU Manager WebUI
  try {
    if (window.ksu && typeof window.ksu.fullScreen === "function") {
      window.ksu.fullScreen(true);
    }
  } catch (_) {}

  let lastHapticAt = 0;
  function haptic(ms = 12) {
    const now = Date.now();
    // Prevent overlapping vibrator calls during fast long-press ticks
    if (now - lastHapticAt < 24) return;
    lastHapticAt = now;
    const dur = Math.max(6, Math.min(40, Number(ms) || 12));
    // Trigger native Android linear motor immediately via KSU root (bypasses WebView vibrate restrictions)
    if (typeof window.ksu !== "undefined" && typeof window.ksu.exec === "function") {
      try {
        const cbName = `__ksu_vib_${now}_${++cbCounter}`;
        window[cbName] = () => { delete window[cbName]; };
        window.ksu.exec(`cmd vibrator_manager synced oneshot ${dur}`, "{}", cbName);
        return;
      } catch (_) {}
    }
    try {
      if (navigator && typeof navigator.vibrate === "function") {
        navigator.vibrate(dur);
      }
    } catch (_) {}
  }

  function clampScale(v) {
    const rounded = Math.round(v * 100) / 100;
    return Math.max(MIN_SCALE, Math.min(MAX_SCALE, rounded));
  }

  /**
   * Makes the numeric readout (.step-val) tappable to open the decimal keyboard.
   * Validates input strictly against [MIN_SCALE, MAX_SCALE]; invalid input is discarded.
   */
  function attachInlineScaleEdit(valEl, getVal, onChange) {
    valEl.addEventListener("click", (e) => {
      e.stopPropagation();
      if (valEl.querySelector("input")) return;
      haptic(10);
      const prev = getVal();
      const input = document.createElement("input");
      input.type = "text";
      input.inputMode = "decimal";
      input.className = "step-input";
      input.value = prev.toFixed(2);

      let committed = false;
      const finish = (apply) => {
        if (committed) return;
        committed = true;
        if (apply) {
          const raw = (input.value || "").trim().replace(/[xX×\s]+$/g, "");
          if (/^\d+(\.\d+)?$/.test(raw)) {
            const parsed = parseFloat(raw);
            if (Number.isFinite(parsed) && parsed >= MIN_SCALE && parsed <= MAX_SCALE) {
              const clean = clampScale(parsed);
              valEl.textContent = `${clean.toFixed(2)}x`;
              haptic(14);
              onChange(clean);
              return;
            }
          }
          // Invalid input: discard and restore previous valid value
          haptic(26);
          showToast(`输入无效，请输入 ${MIN_SCALE.toFixed(2)} ~ ${MAX_SCALE.toFixed(2)} 之间的倍率`);
        }
        valEl.textContent = `${prev.toFixed(2)}x`;
      };

      valEl.textContent = "";
      valEl.appendChild(input);
      input.focus();
      input.select();

      input.addEventListener("keydown", (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          finish(true);
        } else if (ev.key === "Escape") {
          ev.preventDefault();
          finish(false);
        }
      });
      input.addEventListener("blur", () => finish(true));
    });
  }

  /**
   * Gesture-aware haptic stepper:
   *  - Does NOT trigger on pointerdown so vertical scrolling starting on +/- NEVER misfires.
   *  - If finger moves > 8px (scroll gesture), cancels immediately without changing value or vibrating.
   *  - Clean tap (pointerup without drag/long-press) triggers 1 crisp step + motor tick.
   *  - Holding still for 260ms enters nonlinear accelerating repeat (140ms -> 38ms) with rapid motor ticks.
   */
  function attachHapticStepper(btn, delta, getVal, onChange) {
    let holdTimeout = null;
    let repeatTimeout = null;
    let pressing = false;
    let moved = false;
    let longPressActive = false;
    let holdStart = 0;
    let startX = 0;
    let startY = 0;

    const stepOnce = (isRepeat) => {
      const cur = getVal();
      const next = clampScale(cur + delta);
      if (Math.abs(next - cur) < 0.001) {
        haptic(24); // boundary bump
        return false;
      }
      haptic(isRepeat ? 8 : 13);
      onChange(next);
      return true;
    };

    const stop = () => {
      pressing = false;
      btn.classList.remove("pressing");
      if (holdTimeout) { clearTimeout(holdTimeout); holdTimeout = null; }
      if (repeatTimeout) { clearTimeout(repeatTimeout); repeatTimeout = null; }
    };

    const scheduleNext = () => {
      if (!pressing || moved) return;
      const elapsed = Date.now() - holdStart;
      // Nonlinear acceleration curve: 140ms -> 38ms over ~1.3s hold
      const t = Math.min(1, elapsed / 1300);
      const delay = Math.round(140 - 102 * (t * t));
      repeatTimeout = setTimeout(() => {
        if (!pressing || moved) return;
        const movedStep = stepOnce(true);
        if (movedStep) {
          scheduleNext();
        } else {
          stop();
        }
      }, delay);
    };

    btn.addEventListener("pointerdown", (e) => {
      if (e.button !== undefined && e.button !== 0) return;
      pressing = true;
      moved = false;
      longPressActive = false;
      startX = e.clientX;
      startY = e.clientY;
      holdStart = Date.now();
      btn.classList.add("pressing");

      holdTimeout = setTimeout(() => {
        if (!pressing || moved) return;
        longPressActive = true;
        if (stepOnce(false)) {
          scheduleNext();
        } else {
          stop();
        }
      }, 260);
    });

    btn.addEventListener("pointermove", (e) => {
      if (!pressing) return;
      const dist = Math.hypot(e.clientX - startX, e.clientY - startY);
      if (dist > 8) {
        moved = true;
        stop();
      }
    });

    btn.addEventListener("pointerup", () => {
      const shouldTap = pressing && !moved && !longPressActive;
      stop();
      if (shouldTap) {
        stepOnce(false);
      }
    });

    btn.addEventListener("pointercancel", () => {
      moved = true;
      stop();
    });

    btn.addEventListener("contextmenu", (e) => e.preventDefault());
  }

  function ksuExec(cmd) {
    return new Promise((resolve, reject) => {
      if (typeof window.ksu === "undefined" || typeof window.ksu.exec !== "function") {
        reject(new Error("非 KernelSU WebUI 环境"));
        return;
      }
      const cbName = `__ksu_cb_${Date.now()}_${++cbCounter}`;
      window[cbName] = (errno, stdout, stderr) => {
        delete window[cbName];
        resolve({ errno: Number(errno), stdout: stdout || "", stderr: stderr || "" });
      };
      try {
        window.ksu.exec(cmd, "{}", cbName);
      } catch (e) {
        delete window[cbName];
        reject(e);
      }
    });
  }

  function showToast(msg) {
    const el = document.getElementById("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(showToast._t);
    showToast._t = setTimeout(() => el.classList.add("hidden"), 2500);
  }

  function setDirty(dirty) {
    document.getElementById("dirtyBar").classList.toggle("hidden", !dirty);
  }

  function toBase64Utf8(str) {
    const bytes = new TextEncoder().encode(str);
    let bin = "";
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }

  function buildPreviewBg(rawBg, rel, allowBg) {
    if (!allowBg || !rawBg) return "";
    const trimmed = String(rawBg).trim();
    if (/^#[0-9a-fA-F]{6}$/.test(trimmed)) return trimmed;
    const m = trimmed.match(/^linear-gradient\((\d{1,3})deg,\s*(#[0-9a-fA-F]{6})\s+0%,\s*(#[0-9a-fA-F]{6})\s+50%,\s*(#[0-9a-fA-F]{6})\s+100%\)$/);
    if (!m) return "";
    const [, deg, c0, c1, c2] = m;
    const clampedRel = Math.max(0.5, Math.min(1.0, Number(rel) || 1.0));
    if (clampedRel >= 0.995) {
      return `linear-gradient(${deg}deg, ${c0} 0%, ${c1} 50%, ${c2} 100%)`;
    }
    const p0 = ((1 - clampedRel) * 50).toFixed(1);
    const p2 = (100 - (1 - clampedRel) * 50).toFixed(1);
    return `linear-gradient(${deg}deg, ${c0} 0%, ${c0} ${p0}%, ${c1} 50%, ${c2} ${p2}%, ${c2} 100%)`;
  }

  function escapeHtml(s) {
    return String(s || "").replace(/[&<>"']/g, ch => ({
      "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;", "'": "&#39;"
    }[ch]));
  }

  function switchTab(tabId, title) {
    document.querySelectorAll(".tab-page").forEach(p => p.classList.toggle("active", p.id === tabId));
    document.querySelectorAll(".nav-item").forEach(b => b.classList.toggle("active", b.dataset.tab === tabId));
    if (title) document.getElementById("pageTitle").textContent = title;
    window.scrollTo({ top: 0, behavior: "instant" });
  }

  function snapshotSavedScales() {
    savedScales = {};
    for (const [pkg, ov] of Object.entries(config.overrides || {})) {
      savedScales[pkg] = Number(ov.scale || 1.0);
    }
  }

  async function saveConfig() {
    config.enabled = document.getElementById("optEnabled").checked;
    config.enableFullBleed = document.getElementById("optFullBleed").checked;
    config.enableWhitePlate = document.getElementById("optWhitePlate").checked;
    config.enableFakeAdaptiveFix = document.getElementById("optFakeAdaptive").checked;
    config.enableAdaptiveBg = document.getElementById("optAdaptiveBg").checked;

    const b64 = toBase64Utf8(JSON.stringify(config, null, 2) + "\n");
    const res = await ksuExec(`mkdir -p ${DATA_DIR} && echo '${b64}' | base64 -d > ${CONFIG_PATH}.tmp && mv ${CONFIG_PATH}.tmp ${CONFIG_PATH} && chmod 0644 ${CONFIG_PATH}`);
    if (res.errno !== 0) {
      throw new Error(res.stderr || "写入 config.json 失败");
    }
    snapshotSavedScales();
    setDirty(false);
  }

  async function saveAndRefreshLauncher() {
    haptic(15);
    try {
      await saveConfig();
      await ksuExec(`sh ${REFRESH_SCRIPT} --clear-and-restart`);
      showToast("已保存并重启桌面，正在刷新图标…");
      setTimeout(async () => {
        iconCacheBust = Date.now();
        await syncDetected();
        await loadDiagnostics();
      }, 2800);
    } catch (e) {
      showToast("操作失败：" + e.message);
    }
  }

  async function loadAll() {
    try {
      const cfgRes = await ksuExec(`cat ${CONFIG_PATH} 2>/dev/null || echo '{}'`);
      if (cfgRes.stdout.trim()) {
        const parsed = JSON.parse(cfgRes.stdout);
        config = Object.assign({}, config, parsed);
        config.overrides = config.overrides || {};
      }
    } catch (e) {
      console.warn("Load config error", e);
    }

    snapshotSavedScales();
    document.getElementById("optEnabled").checked = !!config.enabled;
    document.getElementById("optFullBleed").checked = config.enableFullBleed !== false;
    document.getElementById("optWhitePlate").checked = config.enableWhitePlate !== false;
    document.getElementById("optFakeAdaptive").checked = config.enableFakeAdaptiveFix !== false;
    document.getElementById("optAdaptiveBg").checked = config.enableAdaptiveBg !== false;
    const gScale = clampScale(Number(config.defaultFullBleedScale || 1.0));
    config.defaultFullBleedScale = gScale;
    config.defaultWhitePlateScale = gScale;
    document.getElementById("valGlobalScale").textContent = `${gScale.toFixed(2)}x`;
    updateHeroDesc();

    await syncDetected();
    await loadDiagnostics();
  }

  function updateHeroDesc() {
    const on = document.getElementById("optEnabled").checked;
    document.getElementById("heroDesc").textContent = on
      ? "已启用 · 自动适配未规范的桌面图标"
      : "已暂停 · 保存并重启桌面后恢复系统原图标";
  }

  async function syncDetected() {
    try {
      const res = await ksuExec(`sh ${REFRESH_SCRIPT} --sync-detected 2>/dev/null || echo '{"apps":[]}'`);
      const parsed = JSON.parse(res.stdout.trim() || '{"apps":[]}');
      detectedApps = Array.isArray(parsed.apps) ? parsed.apps : [];
      iconCacheBust = Date.now();
    } catch (e) {
      detectedApps = [];
    }
    renderApps();
  }

  async function loadDiagnostics() {
    try {
      const scopeRes = await ksuExec(`cat ${SCOPE_PATH} 2>/dev/null || echo ''`);
      const lines = scopeRes.stdout.split("\n").map(l => l.trim()).filter(l => l && !l.startsWith("#"));
      document.getElementById("statScope").textContent = String(lines.length);
      const { modify } = partitionApps();
      document.getElementById("statusText").textContent =
        `${config.enabled ? "运行中" : "已暂停"} · 修改组 ${modify.length} 个 · 作用域 ${lines.length} 个`;
      const chips = document.getElementById("scopeChips");
      chips.innerHTML = lines.length
        ? lines.map(l => `<span class="scope-chip">${escapeHtml(l)}</span>`).join("")
        : `<span class="scope-chip">(空)</span>`;
    } catch (e) {
      document.getElementById("statusText").textContent = "请在 KernelSU 管理器内打开 WebUI";
    }

    try {
      const logRes = await ksuExec(`logcat -d -s KsuIconFix:I KsuIconFix:W KsuIconFix:E 2>/dev/null | tail -n 50`);
      document.getElementById("logView").textContent = logRes.stdout.trim() || "(暂无日志，重启桌面后可见)";
    } catch (e) {
      document.getElementById("logView").textContent = "(读取日志失败)";
    }
  }

  function isInModifyGroup(app) {
    const ov = config.overrides[app.packageName];
    if (ov && ov.mode) {
      if (ov.mode === "exclude") return false;
      if (ov.mode === "force" || ov.mode === "force_auto" || ov.mode === "force_full_bleed" || ov.mode === "force_white_plate") {
        return true;
      }
    }
    return !!(app.action && app.action !== "NONE");
  }

  function partitionApps() {
    const map = new Map();
    for (const app of detectedApps) {
      map.set(app.packageName, Object.assign({}, app));
    }
    for (const [pkg] of Object.entries(config.overrides || {})) {
      if (!map.has(pkg)) {
        map.set(pkg, { packageName: pkg, label: pkg, action: "NONE" });
      }
    }

    const q = searchQuery.trim().toLowerCase();
    const modify = [];
    const keep = [];

    for (const app of map.values()) {
      if (q) {
        const hay = `${app.label || ""} ${app.packageName || ""}`.toLowerCase();
        if (!hay.includes(q)) continue;
      }
      if (isInModifyGroup(app)) {
        modify.push(app);
      } else {
        keep.push(app);
      }
    }

    const cmp = (a, b) => (a.label || a.packageName).localeCompare(b.label || b.packageName, "zh-CN");
    modify.sort(cmp);
    keep.sort(cmp);
    return { modify, keep };
  }

  function moveAppToKeep(app) {
    haptic(14);
    const pkg = app.packageName;
    if (app.action && app.action !== "NONE") {
      config.overrides[pkg] = { mode: "exclude", scale: 1.0 };
    } else {
      delete config.overrides[pkg];
    }
    setDirty(true);
    renderApps();
    showToast(`已将「${app.label || pkg}」移入不修改组`);
  }

  function moveAppToModify(app) {
    haptic(14);
    const pkg = app.packageName;
    if (app.action && app.action !== "NONE") {
      delete config.overrides[pkg];
    } else {
      config.overrides[pkg] = { mode: "force", scale: 1.0 };
    }
    setDirty(true);
    renderApps();
    showToast(`已将「${app.label || pkg}」移入修改组`);
  }

  function renderApps() {
    const { modify, keep } = partitionApps();

    document.getElementById("modifyCount").textContent = String(modify.length);
    document.getElementById("keepCount").textContent = String(keep.length);
    document.getElementById("statModify").textContent = String(modify.length);
    document.getElementById("statKeep").textContent = String(keep.length);
    document.getElementById("navAppBadge").textContent = String(modify.length);

    const listEl = document.getElementById("appList");
    const items = activeGroup === "modify" ? modify : keep;

    if (items.length === 0) {
      listEl.innerHTML = `<div class="empty-card">${activeGroup === "modify" ? "当前修改组没有应用" : "当前不修改组没有应用"}</div>`;
      return;
    }

    listEl.innerHTML = "";
    for (const app of items) {
      const pkg = app.packageName;
      const initial = (app.label || pkg).trim().charAt(0).toUpperCase() || "?";
      const card = document.createElement("div");
      card.className = "app-card";

      if (activeGroup === "modify") {
        const ov = config.overrides[pkg];
        let curScale = clampScale(ov && ov.scale ? Number(ov.scale) : 1.0);
        const baseScale = savedScales[pkg] || 1.0;
        const previewRatio = curScale / baseScale;
        const allowBg = config.enableAdaptiveBg !== false || app.action === "WHITE_PLATE";
        const rawBg = (app.bgCss || app.bgColor || "").trim();
        const initialBg = buildPreviewBg(rawBg, previewRatio, allowBg);
        const frameBgStyle = initialBg ? ` style="background:${initialBg}"` : "";

        card.innerHTML = `
          <div class="app-row">
            <div class="icon-frame"${frameBgStyle}>
              <img src="icons/${encodeURIComponent(pkg)}.png?v=${iconCacheBust}"
                   alt="" loading="lazy"
                   style="transform: scale(${previewRatio.toFixed(3)})"
                   onerror="this.style.display='none';this.nextElementSibling.style.display='block';" />
              <span class="icon-fallback" style="display:none">${escapeHtml(initial)}</span>
            </div>
            <div class="app-meta">
              <div class="app-name">${escapeHtml(app.label || pkg)}</div>
              <div class="app-pkg">${escapeHtml(pkg)}</div>
            </div>
            <div class="right-actions">
              <div class="stepper">
                <button type="button" class="step-btn minus" aria-label="减小">−</button>
                <span class="step-val">${curScale.toFixed(2)}x</span>
                <button type="button" class="step-btn plus" aria-label="增大">＋</button>
              </div>
              <button type="button" class="circle-action-btn trash" title="移入不修改组">${TRASH_SVG}</button>
            </div>
          </div>
        `;

        const frameEl = card.querySelector(".icon-frame");
        const img = card.querySelector(".icon-frame img");
        const valEl = card.querySelector(".step-val");
        const minusBtn = card.querySelector(".step-btn.minus");
        const plusBtn = card.querySelector(".step-btn.plus");
        const trashBtn = card.querySelector(".circle-action-btn.trash");

        const setAppScale = (next) => {
          curScale = next;
          valEl.textContent = `${next.toFixed(2)}x`;
          const rel = next / (savedScales[pkg] || 1.0);
          img.style.transform = `scale(${rel.toFixed(3)})`;
          const dynBg = buildPreviewBg(rawBg, rel, config.enableAdaptiveBg !== false || app.action === "WHITE_PLATE");
          if (dynBg) frameEl.style.background = dynBg;
          const prevMode = (config.overrides[pkg] && config.overrides[pkg].mode)
            ? config.overrides[pkg].mode
            : ((app.action && app.action !== "NONE") ? "auto" : "force");
          if (prevMode === "auto" && Math.abs(next - 1.0) < 0.005) {
            delete config.overrides[pkg];
          } else {
            config.overrides[pkg] = { mode: prevMode, scale: next };
          }
          setDirty(true);
        };

        attachHapticStepper(minusBtn, -SCALE_STEP, () => curScale, setAppScale);
        attachHapticStepper(plusBtn, SCALE_STEP, () => curScale, setAppScale);
        attachInlineScaleEdit(valEl, () => curScale, setAppScale);
        trashBtn.addEventListener("click", () => moveAppToKeep(app));
      } else {
        card.innerHTML = `
          <div class="app-row">
            <div class="icon-frame">
              <img src="icons/${encodeURIComponent(pkg)}.png?v=${iconCacheBust}"
                   alt="" loading="lazy"
                   onerror="this.style.display='none';this.nextElementSibling.style.display='block';" />
              <span class="icon-fallback" style="display:none">${escapeHtml(initial)}</span>
            </div>
            <div class="app-meta">
              <div class="app-name">${escapeHtml(app.label || pkg)}</div>
              <div class="app-pkg">${escapeHtml(pkg)}</div>
            </div>
            <div class="right-actions">
              <button type="button" class="circle-action-btn plus" title="移入修改组">${PLUS_SVG}</button>
            </div>
          </div>
        `;
        card.querySelector(".circle-action-btn.plus").addEventListener("click", () => moveAppToModify(app));
      }

      listEl.appendChild(card);
    }
  }

  // Bind Global Default Scale Haptic Stepper
  const globalMinus = document.querySelector("#globalStepper .minus");
  const globalPlus = document.querySelector("#globalStepper .plus");
  const globalValEl = document.getElementById("valGlobalScale");
  const setGlobalScale = (next) => {
    config.defaultFullBleedScale = next;
    config.defaultWhitePlateScale = next;
    globalValEl.textContent = `${next.toFixed(2)}x`;
    setDirty(true);
  };
  attachHapticStepper(globalMinus, -SCALE_STEP, () => Number(config.defaultFullBleedScale || 1.0), setGlobalScale);
  attachHapticStepper(globalPlus, SCALE_STEP, () => Number(config.defaultFullBleedScale || 1.0), setGlobalScale);
  attachInlineScaleEdit(globalValEl, () => Number(config.defaultFullBleedScale || 1.0), setGlobalScale);

  // Segmented Group Tabs (修改组 / 不修改组)
  document.getElementById("groupSegment").addEventListener("click", (e) => {
    const btn = e.target.closest(".seg-btn");
    if (!btn) return;
    haptic(10);
    activeGroup = btn.dataset.group;
    document.querySelectorAll(".seg-btn").forEach(b => b.classList.toggle("active", b === btn));
    renderApps();
  });

  // Bottom Navigation
  document.querySelectorAll(".nav-item").forEach(btn => {
    btn.addEventListener("click", () => {
      haptic(8);
      switchTab(btn.dataset.tab, btn.dataset.title);
    });
  });

  // Global toggles
  ["optEnabled", "optFullBleed", "optWhitePlate", "optFakeAdaptive", "optAdaptiveBg"].forEach(id => {
    document.getElementById(id).addEventListener("change", () => {
      haptic(10);
      if (id === "optEnabled") updateHeroDesc();
      if (id === "optAdaptiveBg") {
        config.enableAdaptiveBg = document.getElementById("optAdaptiveBg").checked;
        renderApps();
      }
      setDirty(true);
    });
  });

  // Action buttons
  document.getElementById("btnSaveAndRefresh").addEventListener("click", saveAndRefreshLauncher);
  document.getElementById("btnApplyDirty").addEventListener("click", saveAndRefreshLauncher);

  document.getElementById("btnRestartOnly").addEventListener("click", async () => {
    haptic(12);
    try {
      await ksuExec(`sh ${REFRESH_SCRIPT} --restart-only`);
      showToast("已重启桌面");
    } catch (e) {
      showToast("重启失败：" + e.message);
    }
  });

  document.getElementById("btnSyncApps").addEventListener("click", async () => {
    haptic(10);
    showToast("正在刷新应用列表与图标…");
    await syncDetected();
    await loadDiagnostics();
    showToast("刷新完成");
  });

  document.getElementById("btnRefreshLogs").addEventListener("click", async () => {
    haptic(10);
    await ksuExec(`sh ${REFRESH_SCRIPT} --refresh-scope`).catch(() => {});
    await loadDiagnostics();
    showToast("已刷新作用域与日志");
  });

  document.getElementById("btnClearDetected").addEventListener("click", async () => {
    haptic(12);
    await ksuExec(`rm -f ${DATA_DIR}/detected.jsonl ${DATA_DIR}/detected.json`).catch(() => {});
    detectedApps = [];
    renderApps();
    showToast("已清空检测缓存");
  });

  document.getElementById("searchInput").addEventListener("input", e => {
    searchQuery = e.target.value || "";
    renderApps();
  });

  /**
   * 120Hz GPU-composited rubber-band overscroll bounce exclusively on the inner list,
   * keeping topbar, search bar, segmented tabs, and bottom nav 100% locked.
   */
  function attachRubberBandBounce(scroller, inner) {
    let startY = 0;
    let lastY = 0;
    let pullDist = 0;
    let pulling = false;
    let pullDir = 0; // 1 = pulling down at top, -1 = pulling up at bottom

    const rubber = (d) => {
      const maxPull = 76;
      const resistance = 175;
      const abs = Math.abs(d);
      return Math.sign(d) * maxPull * (1 - 1 / (1 + abs / resistance));
    };

    const setOffset = (px, animate) => {
      inner.style.transition = animate
        ? "transform 0.34s cubic-bezier(0.22, 1, 0.36, 1)"
        : "none";
      inner.style.transform = px === 0 ? "translate3d(0, 0, 0)" : `translate3d(0, ${px.toFixed(1)}px, 0)`;
    };

    scroller.addEventListener("touchstart", (e) => {
      if (e.touches.length !== 1) return;
      startY = lastY = e.touches[0].clientY;
      pulling = false;
      pullDir = 0;
      pullDist = 0;
      inner.style.transition = "none";
    }, { passive: true });

    scroller.addEventListener("touchmove", (e) => {
      if (e.touches.length !== 1) return;
      const y = e.touches[0].clientY;
      const dy = y - lastY;
      lastY = y;

      const atTop = scroller.scrollTop <= 0;
      const atBottom = scroller.scrollTop + scroller.clientHeight >= scroller.scrollHeight - 1;

      if (!pulling) {
        if (atTop && dy > 0) {
          pulling = true;
          pullDir = 1;
          pullDist = dy;
        } else if (atBottom && dy < 0) {
          pulling = true;
          pullDir = -1;
          pullDist = dy;
        }
      } else {
        pullDist += dy;
        // If user reversed back past neutral, release pull and resume normal scroll
        if ((pullDir === 1 && pullDist <= 0) || (pullDir === -1 && pullDist >= 0)) {
          pulling = false;
          pullDir = 0;
          pullDist = 0;
          setOffset(0, false);
          return;
        }
      }

      if (pulling) {
        if (e.cancelable) e.preventDefault();
        setOffset(rubber(pullDist), false);
      }
    }, { passive: false });

    const release = () => {
      if (!pulling && pullDist === 0) return;
      pulling = false;
      pullDir = 0;
      pullDist = 0;
      setOffset(0, true);
    };

    scroller.addEventListener("touchend", release, { passive: true });
    scroller.addEventListener("touchcancel", release, { passive: true });
  }

  attachRubberBandBounce(
    document.getElementById("appListScroll"),
    document.getElementById("appList")
  );

  loadAll();
})();
