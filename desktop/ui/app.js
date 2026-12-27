"use strict";

(() => {
  const tauri = window.__TAURI__;
  const invoke = tauri?.core?.invoke;
  const listen = tauri?.event?.listen;

  const state = {
    snapshot: null,
    selectedPeerId: "",
    activeTab: "transfers",
    pinCountdownTimer: null,
    pinExpiresAtMs: 0,
    toastTimer: null,
  };

  const els = {
    peerSelect: document.getElementById("peer-select"),
    peerStatusDot: document.getElementById("peer-status-dot"),
    btnOpenPair: document.getElementById("btn-open-pair"),
    btnOpenSettings: document.getElementById("btn-open-settings"),
    pendingBanner: document.getElementById("pending-send-banner"),
    pendingSummary: document.getElementById("pending-send-summary"),
    btnConfirmPending: document.getElementById("btn-confirm-pending"),
    btnCancelPending: document.getElementById("btn-cancel-pending"),
    dropzone: document.getElementById("dropzone"),
    btnPickFiles: document.getElementById("btn-pick-files"),
    btnPickFolder: document.getElementById("btn-pick-folder"),
    btnPushClipboard: document.getElementById("btn-push-clipboard"),
    toggleClipSync: document.getElementById("toggle-clip-sync"),
    toggleAutoAccept: document.getElementById("toggle-auto-accept"),
    tabTransfers: document.getElementById("tab-transfers"),
    tabClipboard: document.getElementById("tab-clipboard"),
    badgeTransfers: document.getElementById("badge-transfers"),
    badgeClipboard: document.getElementById("badge-clipboard"),
    panelTransfers: document.getElementById("panel-transfers"),
    panelClipboard: document.getElementById("panel-clipboard"),
    btnOpenSaveDir: document.getElementById("btn-open-save-dir"),
    footerLocalInfo: document.getElementById("footer-local-info"),
    toast: document.getElementById("toast"),

    modalPair: document.getElementById("modal-pair"),
    pairLocalAddr: document.getElementById("pair-local-addr"),
    pairPinDisplay: document.getElementById("pair-pin-display"),
    pairPinHint: document.getElementById("pair-pin-hint"),
    btnGenPin: document.getElementById("btn-gen-pin"),
    discoveredUnpairedList: document.getElementById("discovered-unpaired-list"),
    formPairPeer: document.getElementById("form-pair-peer"),
    inputPairIp: document.getElementById("input-pair-ip"),
    inputPairPort: document.getElementById("input-pair-port"),
    inputPairPin: document.getElementById("input-pair-pin"),
    btnAddManualPeer: document.getElementById("btn-add-manual-peer"),

    modalSettings: document.getElementById("modal-settings"),
    formSettings: document.getElementById("form-settings"),
    inputAlias: document.getElementById("input-alias"),
    inputSaveDir: document.getElementById("input-save-dir"),
    btnBrowseSaveDir: document.getElementById("btn-browse-save-dir"),
    inputPort: document.getElementById("input-port"),
    inputNotifyReceive: document.getElementById("input-notify-receive"),
    inputContextMenu: document.getElementById("input-context-menu"),
    btnTestNotification: document.getElementById("btn-test-notification"),
    trustedPeersList: document.getElementById("trusted-peers-list"),
  };

  function showToast(message) {
    if (!els.toast) return;
    els.toast.textContent = message;
    els.toast.classList.remove("hidden");
    if (state.toastTimer) {
      clearTimeout(state.toastTimer);
    }
    state.toastTimer = setTimeout(() => {
      els.toast.classList.add("hidden");
    }, 2800);
  }

  function formatBytes(bytes) {
    if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let idx = 0;
    let val = bytes;
    while (val >= 1024 && idx < units.length - 1) {
      val /= 1024;
      idx += 1;
    }
    return idx === 0 ? `${val} B` : `${val.toFixed(val >= 100 ? 0 : 1)} ${units[idx]}`;
  }

  function formatSpeed(bps) {
    if (!bps || bps <= 0) return "";
    return `${formatBytes(bps)}/s`;
  }

  function formatTime(tsMs) {
    if (!tsMs) return "";
    const d = new Date(tsMs);
    const pad = (n) => String(n).padStart(2, "0");
    return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  }

  function stateLabel(st) {
    switch (st) {
      case "queued": return "排队中";
      case "active": return "传输中";
      case "paused": return "已暂停";
      case "interrupted": return "已中断";
      case "completed": return "已完成";
      case "failed": return "失败";
      default: return st || "";
    }
  }

  function openModal(el) {
    el.classList.remove("hidden");
  }

  function closeModal(el) {
    el.classList.add("hidden");
  }

  function getSelectedTargetId() {
    return state.selectedPeerId || null;
  }

  async function refreshState() {
    if (!invoke) return;
    try {
      const snap = await invoke("get_state");
      state.snapshot = snap;
      renderAll();
    } catch (err) {
      showToast(`加载状态失败: ${err}`);
    }
  }

  function renderAll() {
    const snap = state.snapshot;
    if (!snap) return;

    renderPeerSelector(snap);
    renderPendingBanner(snap);
    renderQuickToggles(snap);
    renderTransfers(snap.transfers || []);
    renderClipboardHistory(snap.clipboard_history || []);
    renderFooter(snap);
    renderPairModalData(snap);
    renderTrustedPeers(snap);
  }

  function renderPeerSelector(snap) {
    const trusted = snap.config?.trusted_peers || [];
    const onlinePeers = snap.online_peers || [];
    const onlineMap = new Map(onlinePeers.map((p) => [p.device_id, p]));

    const prevSelected = state.selectedPeerId;
    els.peerSelect.innerHTML = "";

    const options = [];
    for (const peer of trusted) {
      const online = onlineMap.get(peer.device_id);
      options.push({
        id: peer.device_id,
        label: online ? `${peer.alias} (在线)` : `${peer.alias} (离线)`,
        online: Boolean(online),
        isDefault: snap.config?.default_target_device_id === peer.device_id,
      });
    }

    if (options.length === 0) {
      const opt = document.createElement("option");
      opt.value = "";
      opt.textContent = "未配对设备";
      els.peerSelect.appendChild(opt);
      state.selectedPeerId = "";
      els.peerStatusDot.className = "status-dot offline";
      return;
    }

    for (const item of options) {
      const opt = document.createElement("option");
      opt.value = item.id;
      opt.textContent = item.label;
      els.peerSelect.appendChild(opt);
    }

    let nextId = "";
    if (prevSelected && options.some((o) => o.id === prevSelected)) {
      nextId = prevSelected;
    } else {
      const defOnline = options.find((o) => o.isDefault && o.online);
      const anyOnline = options.find((o) => o.online);
      const defPeer = options.find((o) => o.isDefault);
      nextId = (defOnline || anyOnline || defPeer || options[0]).id;
    }

    state.selectedPeerId = nextId;
    els.peerSelect.value = nextId;

    const current = options.find((o) => o.id === nextId);
    els.peerStatusDot.className = `status-dot ${current?.online ? "online" : "offline"}`;
  }

  function renderPendingBanner(snap) {
    const pending = snap.pending_send_paths || [];
    if (pending.length === 0) {
      els.pendingBanner.classList.add("hidden");
      return;
    }
    els.pendingSummary.textContent = `待发送 ${pending.length} 个项目`;
    els.pendingBanner.classList.remove("hidden");
  }

  function renderQuickToggles(snap) {
    els.toggleClipSync.checked = Boolean(snap.config?.clipboard_sync_enabled);
    els.toggleAutoAccept.checked = Boolean(snap.config?.auto_accept);
  }

  function renderTransfers(transfers) {
    els.badgeTransfers.textContent = String(transfers.length);
    els.panelTransfers.innerHTML = "";

    if (transfers.length === 0) {
      const empty = document.createElement("div");
      empty.className = "empty-state";
      empty.textContent = "暂无传输记录，拖拽文件到上方区域即可极速发送";
      els.panelTransfers.appendChild(empty);
      return;
    }

    for (const item of transfers) {
      const card = document.createElement("div");
      card.className = "item-card";

      const top = document.createElement("div");
      top.className = "item-top";

      const name = document.createElement("div");
      name.className = "item-name";
      const dirArrow = item.direction === "send" ? "↑" : "↓";
      name.textContent = `${dirArrow} ${item.file_name}`;
      name.title = item.relative_path || item.file_name;

      const badge = document.createElement("span");
      badge.className = `state-pill ${item.state}`;
      badge.textContent = stateLabel(item.state);

      top.appendChild(name);
      top.appendChild(badge);
      card.appendChild(top);

      const pct = item.file_size > 0
        ? Math.min(100, Math.round((item.transferred_bytes / item.file_size) * 100))
        : (item.state === "completed" ? 100 : 0);

      const bar = document.createElement("div");
      bar.className = "progress-bar";
      const fill = document.createElement("div");
      fill.className = `progress-fill ${item.state}`;
      fill.style.width = `${pct}%`;
      bar.appendChild(fill);
      card.appendChild(bar);

      const meta = document.createElement("div");
      meta.className = "item-meta";

      const info = document.createElement("span");
      const speedText = item.state === "active" ? formatSpeed(item.speed_bytes_per_sec) : "";
      const parts = [
        item.peer_alias || "未知设备",
        `${formatBytes(item.transferred_bytes)} / ${formatBytes(item.file_size)} (${pct}%)`,
      ];
      if (speedText) parts.push(speedText);
      if (item.error && item.state !== "completed") parts.push(item.error);
      info.textContent = parts.join(" · ");

      const actions = document.createElement("div");
      actions.className = "item-actions";

      if (item.direction === "send") {
        if (item.state === "active" || item.state === "queued") {
          actions.appendChild(makeActionBtn("暂停", "btn-secondary", () => handlePause(item.transfer_id)));
          actions.appendChild(makeActionBtn("取消", "btn-danger", () => handleCancel(item.transfer_id)));
        } else if (item.state === "paused" || item.state === "interrupted" || item.state === "failed") {
          actions.appendChild(makeActionBtn("续传", "btn-primary", () => handleResume(item.transfer_id)));
          if (item.state === "paused") {
            actions.appendChild(makeActionBtn("取消", "btn-danger", () => handleCancel(item.transfer_id)));
          }
        }
      } else if (item.state === "completed" && item.saved_path) {
        actions.appendChild(
          makeActionBtn("打开目录", "btn-secondary", () => handleOpenFileDir(item.saved_path))
        );
      }

      meta.appendChild(info);
      meta.appendChild(actions);
      card.appendChild(meta);

      els.panelTransfers.appendChild(card);
    }
  }

  function renderClipboardHistory(history) {
    els.badgeClipboard.textContent = String(history.length);
    els.panelClipboard.innerHTML = "";

    if (history.length === 0) {
      const empty = document.createElement("div");
      empty.className = "empty-state";
      empty.textContent = "暂无剪贴板同步记录";
      els.panelClipboard.appendChild(empty);
      return;
    }

    for (const item of history) {
      const card = document.createElement("div");
      card.className = "item-card";

      const preview = document.createElement("div");
      preview.className = "clip-preview";
      preview.textContent = item.preview || "(空内容)";
      card.appendChild(preview);

      const meta = document.createElement("div");
      meta.className = "item-meta";

      const info = document.createElement("span");
      const dirLabel = item.direction === "send" ? "发送至" : "来自";
      info.textContent = `${dirLabel} ${item.peer_alias} · ${formatTime(item.timestamp_ms)}`;

      const actions = document.createElement("div");
      actions.className = "item-actions";
      if (item.text_content) {
        actions.appendChild(
          makeActionBtn("复制", "btn-secondary", () => handleCopyText(item.text_content))
        );
      }

      meta.appendChild(info);
      meta.appendChild(actions);
      card.appendChild(meta);

      els.panelClipboard.appendChild(card);
    }
  }

  function renderFooter(snap) {
    const ips = snap.local_ips || [];
    const primaryIp = ips[0] || "127.0.0.1";
    const port = snap.config?.port || 53327;
    const alias = snap.config?.alias || "LocalTransfer";
    els.footerLocalInfo.textContent = `${alias} · ${primaryIp}:${port}`;
  }

  function renderPairModalData(snap) {
    const ips = snap.local_ips || [];
    const port = snap.config?.port || 53327;
    els.pairLocalAddr.textContent = ips.map((ip) => `${ip}:${port}`).join(" / ");

    if (snap.active_pin && snap.active_pin.expires_in_secs > 0) {
      els.pairPinDisplay.textContent = snap.active_pin.pin;
      state.pinExpiresAtMs = Date.now() + snap.active_pin.expires_in_secs * 1000;
      startPinCountdown();
    } else if (!state.pinExpiresAtMs || Date.now() >= state.pinExpiresAtMs) {
      els.pairPinDisplay.textContent = "------";
      els.pairPinHint.textContent = "点击生成一次性配对码（120 秒有效）";
    }

    // List discovered LAN peers that are not yet trusted
    const trustedIds = new Set((snap.config?.trusted_peers || []).map((p) => p.device_id));
    const unpaired = (snap.online_peers || []).filter((p) => !trustedIds.has(p.device_id));
    els.discoveredUnpairedList.innerHTML = "";
    for (const peer of unpaired) {
      const row = document.createElement("div");
      row.className = "peer-row";

      const info = document.createElement("div");
      info.className = "peer-row-info";
      const title = document.createElement("div");
      title.className = "peer-row-name";
      title.textContent = `${peer.alias} (${peer.platform})`;
      const sub = document.createElement("div");
      sub.className = "peer-row-sub";
      sub.textContent = `${peer.ip}:${peer.tcp_port}`;
      info.appendChild(title);
      info.appendChild(sub);

      const fillBtn = makeActionBtn("填入", "btn-secondary", () => {
        els.inputPairIp.value = String(peer.ip);
        els.inputPairPort.value = String(peer.tcp_port);
        els.inputPairPin.focus();
      });

      row.appendChild(info);
      row.appendChild(fillBtn);
      els.discoveredUnpairedList.appendChild(row);
    }
  }

  function renderTrustedPeers(snap) {
    const trusted = snap.config?.trusted_peers || [];
    const onlineSet = new Set((snap.online_peers || []).map((p) => p.device_id));
    const defaultId = snap.config?.default_target_device_id || "";

    els.trustedPeersList.innerHTML = "";
    if (trusted.length === 0) {
      const empty = document.createElement("div");
      empty.className = "muted-text";
      empty.textContent = "暂无已信任设备，请先点击顶部“配对”添加手机或电脑。";
      els.trustedPeersList.appendChild(empty);
      return;
    }

    for (const peer of trusted) {
      const row = document.createElement("div");
      row.className = "peer-row";

      const info = document.createElement("div");
      info.className = "peer-row-info";

      const title = document.createElement("div");
      title.className = "peer-row-name";
      const isOnline = onlineSet.has(peer.device_id);
      const isDefault = defaultId === peer.device_id;
      title.textContent = `${peer.alias}${isDefault ? " ★" : ""}`;

      const sub = document.createElement("div");
      sub.className = "peer-row-sub";
      sub.textContent = `${peer.platform} · ${isOnline ? "在线" : "离线"}${peer.last_ip ? ` · ${peer.last_ip}` : ""}`;

      info.appendChild(title);
      info.appendChild(sub);

      const actions = document.createElement("div");
      actions.className = "peer-row-actions";

      if (!isDefault) {
        actions.appendChild(
          makeActionBtn("设为默认", "btn-secondary", () =>
            patchSettings({ default_target_device_id: peer.device_id }, `已将 ${peer.alias} 设为默认目标`)
          )
        );
      }

      actions.appendChild(
        makeActionBtn(
          peer.clipboard_sync ? "剪贴板:开" : "剪贴板:关",
          peer.clipboard_sync ? "btn-primary" : "btn-secondary",
          () =>
            patchSettings(
              { peer_clipboard_sync: { device_id: peer.device_id, enabled: !peer.clipboard_sync } },
              `已更新 ${peer.alias} 剪贴板权限`
            )
        )
      );

      actions.appendChild(
        makeActionBtn("移除", "btn-danger", () =>
          patchSettings({ remove_peer_id: peer.device_id }, `已移除信任设备 ${peer.alias}`)
        )
      );

      row.appendChild(info);
      row.appendChild(actions);
      els.trustedPeersList.appendChild(row);
    }
  }

  function populateSettingsForm() {
    const snap = state.snapshot;
    if (!snap) return;
    els.inputAlias.value = snap.config?.alias || "";
    els.inputSaveDir.value = snap.config?.save_dir || "";
    els.inputPort.value = String(snap.config?.port || 53327);
    els.inputNotifyReceive.checked = snap.config?.notify_on_receive !== false;
    els.inputContextMenu.checked = Boolean(snap.context_menu_enabled);
  }

  function makeActionBtn(label, extraClass, onClick) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = `btn btn-xs ${extraClass}`;
    btn.textContent = label;
    btn.addEventListener("click", onClick);
    return btn;
  }

  function startPinCountdown() {
    if (state.pinCountdownTimer) {
      clearInterval(state.pinCountdownTimer);
    }
    const tick = () => {
      const secs = Math.max(0, Math.ceil((state.pinExpiresAtMs - Date.now()) / 1000));
      if (secs <= 0) {
        els.pairPinDisplay.textContent = "------";
        els.pairPinHint.textContent = "配对码已过期，请重新生成";
        clearInterval(state.pinCountdownTimer);
        state.pinCountdownTimer = null;
      } else {
        els.pairPinHint.textContent = `一次性配对码剩余有效时间：${secs} 秒`;
      }
    };
    tick();
    state.pinCountdownTimer = setInterval(tick, 1000);
  }

  async function patchSettings(patch, successMsg) {
    if (!invoke) return;
    try {
      await invoke("update_settings", { patch });
      if (successMsg) showToast(successMsg);
      await refreshState();
    } catch (err) {
      showToast(`设置更新失败: ${err}`);
    }
  }

  async function sendFilePaths(paths) {
    if (!invoke || !paths || paths.length === 0) return;
    try {
      const ids = await invoke("send_paths", {
        paths,
        target_device_id: getSelectedTargetId(),
      });
      if (Array.isArray(ids) && ids.length > 0) {
        showToast(`已开始发送 ${ids.length} 个文件`);
      }
      await refreshState();
    } catch (err) {
      showToast(`发送失败: ${err}`);
    }
  }

  async function handlePause(transferId) {
    try {
      await invoke("pause_transfer", { transfer_id: transferId });
    } catch (err) {
      showToast(`暂停失败: ${err}`);
    }
  }

  async function handleResume(transferId) {
    try {
      await invoke("resume_transfer", { transfer_id: transferId });
    } catch (err) {
      showToast(`续传失败: ${err}`);
    }
  }

  async function handleCancel(transferId) {
    try {
      await invoke("cancel_transfer", { transfer_id: transferId });
    } catch (err) {
      showToast(`取消失败: ${err}`);
    }
  }

  async function handleOpenFileDir(path) {
    try {
      await invoke("open_directory_for_file", { path });
    } catch (err) {
      showToast(`打开目录失败: ${err}`);
    }
  }

  async function handleCopyText(text) {
    try {
      await invoke("copy_text", { text });
      showToast("已复制到本机剪贴板");
    } catch (err) {
      showToast(`复制失败: ${err}`);
    }
  }

  function upsertTransferRecord(record) {
    if (!state.snapshot || !record) return;
    const list = state.snapshot.transfers || [];
    const idx = list.findIndex((t) => t.transfer_id === record.transfer_id);
    if (idx >= 0) {
      list[idx] = record;
    } else {
      list.unshift(record);
    }
    list.sort((a, b) => (b.updated_at_ms || 0) - (a.updated_at_ms || 0));
    state.snapshot.transfers = list;
    renderTransfers(list);
  }

  function bindEvents() {
    els.peerSelect.addEventListener("change", () => {
      state.selectedPeerId = els.peerSelect.value;
      if (state.snapshot) renderPeerSelector(state.snapshot);
    });

    els.btnOpenPair.addEventListener("click", () => {
      if (state.snapshot) renderPairModalData(state.snapshot);
      openModal(els.modalPair);
    });

    els.btnOpenSettings.addEventListener("click", () => {
      populateSettingsForm();
      if (state.snapshot) renderTrustedPeers(state.snapshot);
      openModal(els.modalSettings);
    });

    document.querySelectorAll(".modal-close").forEach((btn) => {
      btn.addEventListener("click", () => {
        const targetId = btn.getAttribute("data-close");
        const modal = targetId ? document.getElementById(targetId) : null;
        if (modal) closeModal(modal);
      });
    });

    [els.modalPair, els.modalSettings].forEach((backdrop) => {
      backdrop.addEventListener("click", (e) => {
        if (e.target === backdrop) closeModal(backdrop);
      });
    });

    els.btnConfirmPending.addEventListener("click", async () => {
      const pending = state.snapshot?.pending_send_paths || [];
      if (pending.length > 0) {
        await sendFilePaths(pending);
      }
    });

    els.btnCancelPending.addEventListener("click", async () => {
      if (!invoke) return;
      await invoke("clear_pending_send_paths");
      await refreshState();
    });

    els.btnPickFiles.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        const paths = await invoke("pick_files");
        if (Array.isArray(paths) && paths.length > 0) {
          await sendFilePaths(paths);
        }
      } catch (err) {
        showToast(`选择文件失败: ${err}`);
      }
    });

    els.btnPickFolder.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        const folder = await invoke("pick_folder");
        if (folder) {
          await sendFilePaths([folder]);
        }
      } catch (err) {
        showToast(`选择文件夹失败: ${err}`);
      }
    });

    els.btnPushClipboard.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        const count = await invoke("push_clipboard_now");
        if (count > 0) {
          showToast(`剪贴板已发送至 ${count} 台在线设备`);
        } else {
          showToast("当前没有开启剪贴板同步的在线受信设备");
        }
      } catch (err) {
        showToast(`发送剪贴板失败: ${err}`);
      }
    });

    els.toggleClipSync.addEventListener("change", () => {
      patchSettings({ clipboard_sync_enabled: els.toggleClipSync.checked });
    });

    els.toggleAutoAccept.addEventListener("change", () => {
      patchSettings({ auto_accept: els.toggleAutoAccept.checked });
    });

    els.tabTransfers.addEventListener("click", () => {
      state.activeTab = "transfers";
      els.tabTransfers.classList.add("active");
      els.tabClipboard.classList.remove("active");
      els.panelTransfers.classList.remove("hidden");
      els.panelClipboard.classList.add("hidden");
    });

    els.tabClipboard.addEventListener("click", () => {
      state.activeTab = "clipboard";
      els.tabClipboard.classList.add("active");
      els.tabTransfers.classList.remove("active");
      els.panelClipboard.classList.remove("hidden");
      els.panelTransfers.classList.add("hidden");
    });

    els.btnOpenSaveDir.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        await invoke("open_save_dir");
      } catch (err) {
        showToast(`打开保存目录失败: ${err}`);
      }
    });

    els.btnGenPin.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        const info = await invoke("generate_pair_pin");
        els.pairPinDisplay.textContent = info.pin;
        state.pinExpiresAtMs = Date.now() + (info.expires_in_secs || 120) * 1000;
        startPinCountdown();
      } catch (err) {
        showToast(`生成配对码失败: ${err}`);
      }
    });

    els.formPairPeer.addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!invoke) return;
      const ip = els.inputPairIp.value.trim();
      const port = Number.parseInt(els.inputPairPort.value, 10) || 53327;
      const pin = els.inputPairPin.value.trim();
      if (!ip || !pin) {
        showToast("请填写完整的 IP 和 6 位配对码");
        return;
      }
      try {
        const peer = await invoke("pair_with_peer", { ip, port, pin });
        els.inputPairPin.value = "";
        showToast(`已成功配对设备: ${peer.alias}`);
        closeModal(els.modalPair);
        await refreshState();
      } catch (err) {
        showToast(`${err}`);
      }
    });

    els.btnAddManualPeer.addEventListener("click", async () => {
      if (!invoke) return;
      const ip = els.inputPairIp.value.trim();
      const port = Number.parseInt(els.inputPairPort.value, 10) || 53327;
      if (!ip) {
        showToast("请输入目标设备 IP");
        return;
      }
      try {
        await invoke("add_manual_peer", { ip, port });
        showToast(`已添加手动设备 ${ip}:${port}`);
        await refreshState();
      } catch (err) {
        showToast(`添加失败: ${err}`);
      }
    });

    els.btnBrowseSaveDir.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        const folder = await invoke("pick_folder");
        if (folder) {
          els.inputSaveDir.value = folder;
        }
      } catch (err) {
        showToast(`选择目录失败: ${err}`);
      }
    });

    els.btnTestNotification.addEventListener("click", async () => {
      if (!invoke) return;
      try {
        await invoke("test_notification");
        showToast("已发送测试通知，请查看 Windows 右下角");
      } catch (err) {
        showToast(`发送通知失败: ${err}`);
      }
    });

    els.formSettings.addEventListener("submit", async (e) => {
      e.preventDefault();
      const portNum = Number.parseInt(els.inputPort.value, 10);
      await patchSettings(
        {
          alias: els.inputAlias.value.trim(),
          save_dir: els.inputSaveDir.value.trim(),
          port: Number.isFinite(portNum) ? portNum : undefined,
          notify_on_receive: els.inputNotifyReceive.checked,
          context_menu_enabled: els.inputContextMenu.checked,
        },
        "设置已保存"
      );
      closeModal(els.modalSettings);
    });
  }

  async function setupTauriEvents() {
    if (!listen) return;

    await listen("state-changed", () => {
      refreshState();
    });

    await listen("peers-updated", (event) => {
      if (!state.snapshot) return;
      state.snapshot.online_peers = Array.isArray(event.payload) ? event.payload : [];
      renderPeerSelector(state.snapshot);
      renderPairModalData(state.snapshot);
      renderTrustedPeers(state.snapshot);
    });

    await listen("transfers-updated", (event) => {
      upsertTransferRecord(event.payload);
    });

    // Tauri v2 native OS drag-and-drop events (receive full filesystem paths)
    await listen("tauri://drag-enter", () => {
      els.dropzone.classList.add("drag-over");
    });

    await listen("tauri://drag-leave", () => {
      els.dropzone.classList.remove("drag-over");
    });

    await listen("tauri://drag-drop", (event) => {
      els.dropzone.classList.remove("drag-over");
      const payload = event.payload;
      const paths = Array.isArray(payload) ? payload : payload?.paths;
      if (Array.isArray(paths) && paths.length > 0) {
        sendFilePaths(paths);
      }
    });
  }

  async function init() {
    bindEvents();
    await setupTauriEvents();
    await refreshState();
  }

  document.addEventListener("DOMContentLoaded", init);
})();
