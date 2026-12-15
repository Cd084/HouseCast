"use strict";

let state = null;

async function api(path, opts = {}) {
  const r = await fetch(path, {
    headers: { "Content-Type": "application/json" },
    ...opts,
    body: opts.body ? JSON.stringify(opts.body) : undefined,
  });
  if (!r.ok) {
    const t = await r.text();
    alert(`${r.status}: ${t}`);
    throw new Error(t);
  }
  return r.json();
}

const editNode = (id, body) => api(`/api/nodes/${encodeURIComponent(id)}`, { method: "POST", body }).then(render);
const editGroup = (id, body) => api(`/api/groups/${encodeURIComponent(id)}`, { method: "POST", body }).then(render);
const nodeCmd = (id, cmd) => api(`/api/nodes/${encodeURIComponent(id)}/command`, { method: "POST", body: { cmd } });

async function poll() {
  try {
    // Don't redraw under someone's cursor.
    const a = document.activeElement;
    if (!(a && a.closest("main, section") && (a.tagName === "INPUT" || a.tagName === "SELECT"))) {
      render(await (await fetch("/api/state")).json());
    }
  } catch (e) {
    setConn(false, "admin unreachable");
  }
  setTimeout(poll, 2000);
}

function setConn(ok, text) {
  const el = document.getElementById("conn");
  el.textContent = text;
  el.className = "pill " + (ok ? "ok" : "bad");
}

function renderFooter(s) {
  const f = document.getElementById("footer");
  if (!f) return;
  const u = s.updates || {};
  const checked = u.checked ? new Date(u.checked * 1000).toLocaleString() : "not yet";
  f.innerHTML = `Server ${esc(s.server_version || "?")} · latest app release: ${esc(u.latest ? "v" + u.latest : "none")}
    (${esc(u.repo || "")}, checked ${esc(checked)}${u.error ? ", " + esc(u.error) : ""})
    · <a href="/apk">APK downloads</a> · <button id="check-updates">Check now</button>`;
  document.getElementById("check-updates").onclick = () => api("/api/updates/check", { method: "POST" }).then(render);
}

function render(s) {
  state = s;
  renderFooter(s);
  loadSwitches(s);
  setConn(s.snapserver.connected, s.snapserver.connected ? `snapserver ${s.snapserver.host}` : "snapserver disconnected");
  renderPlayers(s);
  const byId = Object.fromEntries(s.nodes.map((n) => [n.id, n]));

  const pending = s.nodes.filter((n) => !n.approved && (n.registered || n.snap?.connected));
  const pend = document.getElementById("pending");
  pend.replaceChildren(...pending.map((n) => nodeCard(n, s)));
  if (!pending.length) pend.innerHTML = '<p class="empty">Nothing waiting.</p>';

  const zones = document.getElementById("zones");
  zones.replaceChildren(
    ...s.groups.map((g, i) => {
      const members = g.clients.map((id) => byId[id]).filter((n) => n && n.approved);
      const offline = s.nodes.filter((n) => n.approved && !n.snap && g === s.groups[0]);
      const z = document.createElement("div");
      z.className = "zone";
      const head = document.createElement("div");
      head.className = "zone-head";

      const name = document.createElement("input");
      name.value = g.name || `Zone ${i + 1}`;
      name.onchange = () => editGroup(g.id, { name: name.value });

      const stream = document.createElement("select");
      for (const st of s.streams) {
        const o = new Option(`${st.id} (${st.status})`, st.id, false, st.id === g.stream_id);
        stream.add(o);
      }
      stream.onchange = () => editGroup(g.id, { stream_id: stream.value });

      const mute = document.createElement("button");
      mute.textContent = g.muted ? "Unmute zone" : "Mute zone";
      if (g.muted) mute.className = "primary";
      mute.onclick = () => editGroup(g.id, { muted: !g.muted });

      head.append(name, stream, mute);
      const cards = document.createElement("div");
      cards.className = "cards";
      cards.append(...members.map((n) => nodeCard(n, s)), ...offline.map((n) => nodeCard(n, s)));
      if (!cards.children.length) cards.innerHTML = '<p class="empty">No approved nodes in this zone.</p>';
      z.append(head, cards);
      return z;
    })
  );
  if (!s.groups.length) zones.innerHTML = '<p class="empty">No Snapcast clients connected yet.</p>';
}

function renderPlayers(s) {
  const el = document.getElementById("players");
  el.replaceChildren(
    ...Object.entries(s.players).map(([name, p]) => {
      const card = document.createElement("div");
      card.className = "card player";
      const img = document.createElement("img");
      img.alt = "";
      if (p.art) img.src = p.art;
      const body = document.createElement("div");
      const title = p.title ? `${p.title}` : p.reachable ? "Nothing playing" : `${name} unreachable`;
      const by = p.cast_by ? ` · cast by ${p.cast_by}` : "";
      const live = p.on_speakers && p.state !== "stopped" ? " · on the speakers" : "";
      let note;
      if (p.source === "spotify") {
        note = p.note + (p.error ? ` (${p.error})` : "");
      } else {
        const users = Object.entries(s.plex_users || {});
        const reg = users.length
          ? users.map(([u, st]) => `${u}${st.startsWith("registered") ? "" : " (" + st + ")"}`).join(", ")
          : "not registered with Plex yet (HC_PLEX_TOKEN?)";
        note = `Cast target for: ${reg}`;
      }
      body.innerHTML = `<div class="sub">${esc(name)} · ${esc(p.state)}${esc(by)}${esc(live)}</div><div class="title">${esc(title)}</div>
        <div class="sub">${esc([p.artist, p.album].filter(Boolean).join(" — "))}</div>
        <div class="sub small">${esc(note)}</div>`;
      const ctl = document.createElement("div");
      ctl.className = "ctl";
      const playing = p.state === "playing";
      const buttons = {
        skipPrevious: ["⏮", "skipPrevious"],
        playpause: [playing ? "⏸" : "▶", playing ? "pause" : "play"],
        skipNext: ["⏭", "skipNext"],
        stop: ["⏹", "stop"],
      };
      for (const [label, action] of (p.controls || ["skipPrevious", "playpause", "skipNext"]).map((c) => buttons[c])) {
        const b = document.createElement("button");
        b.textContent = label;
        b.disabled = !p.reachable;
        b.onclick = () => api(`/api/players/${encodeURIComponent(name)}/${action}`, { method: "POST" });
        ctl.append(b);
      }
      body.append(ctl);
      card.append(img, body);
      return card;
    })
  );
}

// Home Assistant switches for the "Charger plug" picker; refreshed every 5 min.
let haSwitches = [];
let haLoaded = 0;
async function loadSwitches(s) {
  if (!s.charger?.enabled || Date.now() - haLoaded < 300000) return;
  haLoaded = Date.now();
  try {
    const r = await fetch("/api/ha/switches");
    if (r.ok) {
      haSwitches = await r.json();
      if (state) render(state);
    }
  } catch (e) {
    /* HA unreachable: picker just shows the current plug */
  }
}

function nodeCard(n, s) {
  const el = document.getElementById("node-tpl").content.firstElementChild.cloneNode(true);
  const $ = (sel) => el.querySelector(sel);
  const snap = n.snap;
  const playing = snap && snap.connected;
  $(".dot").className = "dot " + (playing ? "on" : n.online ? "warn" : "");
  $(".dot").title = playing ? "streaming" : n.online ? "app online, not streaming" : "offline";

  $(".name").value = n.name;
  $(".name").onchange = (e) => editNode(n.id, { name: e.target.value });
  const info = n.info || {};
  const latest = s.updates?.latest;
  $(".meta").textContent = [
    info.model,
    info.android && `Android ${info.android}`,
    snap?.ip,
    n.app_version && `app v${n.app_version}${n.update_available ? ` → v${latest} available` : ""}`,
    !n.registered && snap?.client,
  ].filter(Boolean).join(" · ");
  if (n.update_available) {
    const u = $(".update");
    u.hidden = false;
    u.disabled = !n.online;
    u.onclick = async () => {
      await nodeCmd(n.id, "update");
      u.textContent = "Prompt sent to phone";
    };
  }

  const muted = snap ? snap.muted : true;
  $(".mute").textContent = muted ? "🔇" : "🔊";
  $(".mute").disabled = !snap;
  $(".mute").onclick = () => editNode(n.id, { muted: !muted });
  $(".vol").value = snap ? snap.volume : 0;
  $(".vol").disabled = !snap;
  $(".volv").textContent = snap ? snap.volume : "–";
  $(".vol").oninput = (e) => ($(".volv").textContent = e.target.value);
  $(".vol").onchange = (e) => editNode(n.id, { volume: +e.target.value });

  $(".lat").value = snap ? snap.latency : (n.latency_by_route[n.status.route] ?? 0);
  $(".lat").onchange = (e) => editNode(n.id, { latency: +e.target.value });
  const st = n.status || {};
  $(".route").textContent = st.route_name ? `via ${st.route_name}` : "";

  const bits = [];
  if (st.sync_error_ms != null) bits.push(`sync ${st.sync_error_ms.toFixed(1)} ms`);
  if (st.buffer_ms != null) bits.push(`buffer ${Math.round(st.buffer_ms)} ms`);
  if (st.underruns) bits.push(`${st.underruns} underruns`);
  if (st.battery != null) {
    let b = `🔋${st.battery}%${st.charging ? "⚡" : ""}`;
    if (st.battery_mv) b += ` ${(st.battery_mv / 1000).toFixed(2)} V`;
    if (st.battery_temp_c != null) b += ` ${Math.round(st.battery_temp_c)}°C`;
    bits.push(b);
    if (st.battery_health && st.battery_health !== "good" && st.battery_health !== "unknown") {
      bits.push(`⚠ battery ${st.battery_health.replace("_", " ")}`);
    } else if (!st.charging && st.battery >= 30 && st.battery_mv && st.battery_mv < 3550) {
      // A healthy cell at 30%+ sits around 3.7 V; this low means it sags under load.
      bits.push("⚠ battery looks worn (low voltage)");
    }
  }
  if (st.wifi_rssi != null) bits.push(`Wi-Fi ${st.wifi_rssi} dBm`);
  if (st.quiet) bits.push(
    st.quiet === "dnd" ? "🔕 quiet" : st.quiet === "volumes" ? "🔕 quiet (no DND access)" : st.quiet === "off" ? "🔔 other sounds ON" : `⚠ ${st.quiet}`
  );
  if (n.last_seen && !n.online) bits.push(`last seen ${new Date(n.last_seen * 1000).toLocaleString()}`);
  $(".sync").textContent = bits.join(" · ");

  // Battery care: which Home Assistant plug this phone's charger is on.
  if (s.charger && s.charger.enabled && n.registered) {
    $(".charge").hidden = false;
    const plug = $(".plug");
    const cur = n.charge?.plug || "";
    for (const sw of haSwitches) plug.add(new Option(sw.name, sw.entity_id));
    if (cur && !haSwitches.some((sw) => sw.entity_id === cur)) plug.add(new Option(cur, cur));
    plug.value = cur;
    plug.onchange = () => editNode(n.id, { charge_plug: plug.value });
    const c = n.charge;
    const mode = $(".cmode");
    mode.hidden = !c;
    mode.value = c?.mode || "smart";
    mode.onchange = () => editNode(n.id, { charge_mode: mode.value });
    $(".plugst").textContent = c
      ? [`plug ${c.state ?? "?"}`, c.mode === "always" ? "" : `keeps ${s.charger.low}–${s.charger.high}%`, c.last_action]
          .filter(Boolean).join(" · ")
      : "";
    const f = $(".fault");
    f.hidden = !c?.fault;
    f.textContent = c?.fault ? `⚠ ${c.fault}` : "";
  }

  const move = $(".move");
  s.groups.forEach((g, i) => {
    if (snap && g.id !== snap.group_id) move.add(new Option(g.name || `Zone ${i + 1}`, g.id));
  });
  move.add(new Option("New zone", "__new"));
  move.disabled = !snap;
  move.onchange = () => editNode(n.id, move.value === "__new" ? { new_group: true } : { group_id: move.value });

  for (const cmd of ["calibrate", "identify"]) {
    const b = $("." + cmd);
    b.disabled = !n.registered || !n.online;
    b.onclick = async () => {
      await nodeCmd(n.id, cmd);
      b.textContent = "Sent";
      setTimeout(() => (b.textContent = cmd[0].toUpperCase() + cmd.slice(1)), 3000);
    };
  }
  $(".approve").textContent = n.approved ? "Revoke" : "Approve";
  if (!n.approved) $(".approve").className = "approve primary";
  $(".approve").onclick = () => editNode(n.id, { approved: !n.approved });
  $(".forget").onclick = () => {
    if (confirm(`Forget ${n.name}? It will need to register (and be approved) again.`)) {
      api(`/api/nodes/${encodeURIComponent(n.id)}`, { method: "DELETE" }).then(render);
    }
  };
  return el;
}

function esc(s) {
  return String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

poll();

// ---- backup / restore
(() => {
  const btn = document.getElementById("restore-btn");
  const file = document.getElementById("restore-file");
  const msg = document.getElementById("restore-msg");
  if (!btn) return;
  btn.onclick = () => file.click();
  file.onchange = async () => {
    const f = file.files[0];
    file.value = "";
    if (!f) return;
    let data;
    try {
      data = JSON.parse(await f.text());
    } catch {
      alert("That file isn't a HouseCast backup (not JSON).");
      return;
    }
    if (!data || !data.housecast_backup) {
      alert("That file isn't a HouseCast backup.");
      return;
    }
    const when = data.created ? new Date(data.created * 1000).toLocaleString() : "unknown date";
    const count = (data.nodes || []).length;
    if (!confirm(`Restore the backup from ${when} (${count} node${count === 1 ? "" : "s"})?

This replaces all current nodes and settings.`)) return;
    msg.textContent = "restoring…";
    try {
      const r = await api("/api/restore", { method: "POST", body: data });
      msg.textContent = `restored ${r.nodes} node${r.nodes === 1 ? "" : "s"}, ${r.volumes} volume${r.volumes === 1 ? "" : "s"}`;
      render(r.state);
    } catch {
      msg.textContent = "restore failed";
    }
  };
})();
