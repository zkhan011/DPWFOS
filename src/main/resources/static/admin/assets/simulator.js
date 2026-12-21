(() => {
  'use strict';
  const root = document.getElementById('sim-console');
  if (!root) return;
  const el = id => document.getElementById(id);
  const mode = el('fms-mode'), url = el('fms-url'), idem = el('fms-idempotency');
  const editor = el('job-payload'), select = el('live-vehicle'), send = el('dispatch-job');
  let snapshot = null, dirty = false, connected = false, sending = false, revision = null;
  const raw = () => el('input-kind').value === 'raw';
  const tosBase = root.dataset.base.replace(/simulator\/console$/, 'tos');
  const newId = () => {
    if (crypto.randomUUID) return crypto.randomUUID();
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
    return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
  };
  let submission = newId();
  const draftChanged = () => { submission = newId(); updateGate(); };
  const result = text => { el('console-result').textContent = text; };
  async function request(path, data, base = root.dataset.base) {
    const options = {credentials: 'same-origin', cache: 'no-store', headers: {'Accept': 'application/json'}};
    if (data) {
      options.method = 'POST';
      options.body = new URLSearchParams({...data, [root.dataset.csrfName]: root.dataset.csrfToken});
    }
    const response = await fetch(base + path, options);
    if (response.redirected) throw new Error('Session expired. Sign in again; copy your draft before refreshing.');
    let body;
    try { body = await response.json(); } catch (_) { throw new Error('Session expired or server unavailable. Copy your draft before refreshing.'); }
    if (!response.ok) {
      const hints = {
        REAL_POSITION_REQUIRED: 'No usable position. Select the logged-in vehicle, choose its location and click Confirm real position.',
        UNMAPPED_REAL_POSITION: 'Open TOS job orders and approve the reported currentPos under Vehicle sessions and positions.',
        NEWER_OR_FRESH_POSITION_EXISTS: 'A recent position already exists. Review the live position before sending.'
      };
      throw new Error(hints[body.error] || body.error || ('Request failed: HTTP ' + response.status));
    }
    return body;
  }
  function table(id, rows, keys, empty) {
    const body = el(id);
    body.replaceChildren();
    if (!rows.length) {
      const tr = document.createElement('tr'), td = document.createElement('td');
      td.colSpan = keys.length; td.textContent = empty; tr.append(td); body.append(tr); return;
    }
    for (const row of rows) {
      const tr = document.createElement('tr');
      for (const key of keys) { const td = document.createElement('td'); td.textContent = row[key] ?? '—'; tr.append(td); }
      body.append(tr);
    }
  }
  function updateGate() {
    let vehicle, needsPosition;
    try { const job = JSON.parse(editor.value);
      needsPosition = raw() || job.jobState === 'DISPATCH';
      vehicle = raw() ? job.recapObjs.recapObj[0].che_carry : job.vehicleId; } catch (_) { /* backend performs full validation */ }
    const settings = snapshot?.settings;
    const loggedIn = snapshot?.vehicles.some(v => v.vehicle_id === vehicle && v.origin === settings.mode && v.eligible === true);
    const reported = snapshot?.vehicles.find(v => v.origin === 'REAL' && v.vehicle_id === vehicle)?.current_pos;
    const unmapped = settings?.mode === 'REAL' && needsPosition && reported && !snapshot.locationKeys.includes(reported);
    const missing = settings?.mode === 'REAL' && needsPosition && !reported;
    send.disabled = Boolean(unmapped || missing) || !connected || !snapshot?.enabled || dirty || sending || !loggedIn;
    el('dispatch-hint').textContent = !connected ? 'Live status unavailable. Sending is disabled.'
      : dirty ? 'Save FMS settings before sending.' : !snapshot.enabled ? 'Enable the simulator module first.'
      : !loggedIn ? 'Payload vehicleId must match a vehicle logged in for the selected FMS mode.'
      : unmapped ? `${vehicle} · currentPos "${reported}" needs an approved location mapping. Open the mapping link beside the vehicle selector.`
      : missing ? `${vehicle} has no position. Confirm a location before dispatch.`
      : `Ready: ${vehicle} → ${settings.mode === 'REAL' ? settings.fms_url : 'simulated FMS'}. Payload is validated again before acceptance.`;
    const selected = snapshot?.vehicles.find(v => v.origin === 'REAL' && v.vehicle_id === select.value && v.eligible);
    const key = unmapped ? reported : selected?.current_pos;
    el('mapping-link').href = tosBase + (key ? '?positionKey=' + encodeURIComponent(key) : '') + '#positions';
    el('real-position').hidden = settings?.mode !== 'REAL' || dirty;
    el('confirm-position').disabled = !connected || !selected || dirty;
    el('last-position').textContent = selected?.current_pos
      ? `${selected.last_known ? 'Last known' : 'Recent'}: ${selected.current_pos} · ${selected.manual_by ? 'Manual' : 'VehicleStatus'} · ${new Date(selected.observed).toLocaleString()}`
      : selected ? 'No position recorded.' : 'Choose a logged-in vehicle first.';
    el('sim-session').hidden = settings?.mode === 'REAL';
    el('mock-options').hidden = settings?.mode === 'REAL';
    const auto = document.querySelector('form[action$="/admin/simulator/run"] button');
    if (auto) auto.disabled = !connected || settings?.mode === 'REAL';
  }
  async function refresh() {
    try {
      const data = await request('/status');
      if (revision !== null && revision !== data.settings.revision && dirty)
        result('FMS settings changed in another session. Your edits are preserved. Reload settings before saving; your old revision will be rejected.');
      if (JSON.stringify(snapshot?.locationKeys) !== JSON.stringify(data.locationKeys)) {
        const keys = data.locationKeys || [];
        el('real-pos').replaceChildren(new Option(keys.length ? 'Choose location' : 'Approve a mapping first', ''),
          ...keys.map(key => new Option(key, key)));
      }
      snapshot = data; if (!dirty) revision = data.settings.revision; connected = true;
      if (!dirty) { mode.value = data.settings.mode; url.value = data.settings.fms_url; idem.checked = data.settings.idempotency_confirmed; }
      el('live-status').textContent = 'Live · ' + new Date().toLocaleTimeString();
      el('route-summary').textContent = 'Saved mode: ' + data.settings.mode + (data.settings.mode === 'REAL' ? ' · ' + data.settings.fms_url : ' · loopback mock receiver');
      const previous = select.value;
      select.replaceChildren(new Option('Choose a logged-in vehicle', ''));
      data.vehicles.filter(v => v.origin === data.settings.mode && v.eligible === true)
        .forEach(v => select.add(new Option(v.vehicle_id + ' · ' + v.user_name, v.vehicle_id)));
      if ([...select.options].some(o => o.value === previous)) select.value = previous;
      table('vehicle-status', data.vehicles.map(v => ({...v, status: v.session_status})),
        ['origin','vehicle_id','status','user_name','event_time'], 'No vehicle sessions received.');
      table('session-events',data.events,['received_at','origin','vehicle_id','action','user_name','event_time'],'Waiting for FMS login/logout events.');
      table('manual-deliveries',data.dispatches,['msg_id','vehicle_id','mode','destination','state','last_outcome'],'No manual jobs submitted.');
    } catch (error) { connected = false; el('live-status').textContent = error.message; }
    updateGate();
  }
  [mode,url,idem].forEach(input => input.addEventListener('input', () => { dirty = true; updateGate(); }));
  editor.addEventListener('input', draftChanged);
  el('input-kind').addEventListener('change', draftChanged);
  el('mock-response').addEventListener('change', draftChanged);
  select.addEventListener('change', () => { el('real-pos').value = ''; updateGate(); });
  el('confirm-position').onclick = async () => {
    const vehicle = select.value, currentPos = el('real-pos').value.trim();
    if (!currentPos) return result('Enter a verified location key from TOS job orders.');
    if (!window.confirm(`Confirm ${vehicle} is now at ${currentPos}? This can release waiting jobs.`)) return;
    try {
      await request('/manual-position', {vehicle, currentPos}, tosBase);
      result(`Recorded ${vehicle} at ${currentPos}. Preview the job to verify fromPosition.`);
      el('real-pos').value = '';
      await refresh();
    } catch (error) { result(error.message); }
  };
  el('sim-status').onclick = async () => {
    try {
      await request('/position', {vehicle: el('sim-vehicle').value, currentPos: el('sim-pos').value}, tosBase);
      result('Simulated position recorded.');
    } catch (error) { result(error.message); }
  };
  el('reload-fms-settings').addEventListener('click',async()=>{dirty=false;await refresh();result('Saved FMS settings reloaded. Your job draft is unchanged.');});
  el('fms-settings').addEventListener('submit', async event => {
    event.preventDefault();
    try {
      await request('/settings',{mode:mode.value,url:url.value,idempotency:idem.checked,revision});
      dirty = false; result('FMS settings saved. Already queued jobs retain their original destination.'); await refresh();
    } catch (error) { result(error.message); }
  });
  el('apply-vehicle').addEventListener('click', () => {
    try {
      if (!select.value) throw new Error('Choose a logged-in vehicle first.');
      const body = JSON.parse(editor.value); if (raw()) body.recapObjs.recapObj.forEach(row => row.che_carry = select.value);
      else body.vehicleId = select.value;
      editor.value = JSON.stringify(body,null,2); draftChanged();
    } catch (error) { result(error.message); }
  });
  async function template() {
    try {
      const vehicle = select.value || (snapshot?.settings.mode === 'REAL' ? '' : el('sim-vehicle').value);
      if (!vehicle) throw new Error('Wait for a real FMS login and select a vehicle first.');
      const body = await request('/template?vehicle=' + encodeURIComponent(vehicle));
      el('input-kind').value = 'canonical';
      editor.value = body.payload; draftChanged(); result('New message ID and timestamp generated. Edit and validate before sending.'); updateGate();
    } catch (error) { result(error.message); }
  }
  el('new-job').addEventListener('click', () => {
    if (!editor.value || window.confirm('Replace the current draft with a new job template?')) template();
  });
  el('format-job').addEventListener('click', () => {
    try { editor.value = JSON.stringify(JSON.parse(editor.value),null,2); result('JSON formatted.'); }
    catch (error) { result('Invalid JSON: ' + error.message); }
    updateGate();
  });
  function showDraft(job) {
    editor.value = JSON.stringify(job, null, 2);
    el('mapped-job').textContent = '';
    draftChanged();
  }
  function scenario(label, action) {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = label;
    button.onclick = async () => {
      try { await action(); } catch (error) { result(error.message); }
    };
    el('scenarios').append(button);
  }
  for (const type of ['LOAD', 'DSCH', 'YARD']) {
    for (const stage of ['pickup', 'delivery']) {
      scenario(type + ' ' + stage, async () => {
        const vehicle = select.value || el('sim-vehicle').value;
        const job = JSON.parse((await request('/template?vehicle=' + encodeURIComponent(vehicle))).payload);
        const detail = job.jobDetails[0];
        const yard = detail.fromPosition, crane = detail.toPosition;
        job.jobType = type;
        job.jobAction = stage === 'pickup' ? 'LOAD' : 'UNLOAD';
        if (type === 'YARD') job.vesselVisit = null;
        const atCrane = (type === 'DSCH') === (stage === 'pickup') && type !== 'YARD';
        detail.toPosition = atCrane ? crane : yard;
        detail.fromPosition = atCrane ? yard : crane;
        if (type === 'YARD') detail.fromPosition = {type: 'YARD', yardPosition: {blockId: 'B04', bay: '08', laneNo: '01'}};
        el('input-kind').value = 'canonical';
        showDraft(job);
      });
    }
  }
  function editCanonical(edit) {
    if (raw()) throw new Error('Choose a canonical scenario to edit command fields.');
    const job = JSON.parse(editor.value);
    edit(job);
    job.msgId = 'SIM-' + newId();
    job.eventTimestamp = new Date().toISOString();
    showDraft(job);
  }
  for (const [flag, label] of [['N','Single container'],['T','Bound twin'],['Y','Unbound pair']]) {
    scenario(label, () => editCanonical(job => {
      const first = job.jobDetails[0];
      first.twinFlag = flag;
      job.jobDetails = [first];
      if (flag !== 'N') {
        first.container.vehiclePos = 'F';
        const second = structuredClone(first);
        second.container.cntrNo = first.container.cntrNo === 'MSCU7654321' ? 'AWSU1234567' : 'MSCU7654321';
        second.container.vehiclePos = 'A';
        job.jobDetails.push(second);
      }
    }));
  }
  for (const state of ['UPDATE', 'CANCEL', 'FINISH']) {
    scenario(state + ' Job', () => editCanonical(job => job.jobState = state));
  }
  scenario('Suspended', () => editCanonical(job => job.seqNo = '100'));
  scenario('Load raw scenario', () => {
    el('input-kind').value = 'raw';
    showDraft({recapObjs: {recapObj: [{
      assignment_id: newId(), source_revision: new Date().toISOString(), priority: '1',
      che_carry: select.value || el('sim-vehicle').value, move_type: 'DSCH', mi_status_code: '7',
      operation_visit: 'SIM-VISIT', container_number: 'ESDU4414459', container_type: '45G1',
      gross_weight_in_mt: '29.0', on_truck_position: 'C', mi_is_pier_twin: 'single',
      quay_crane: 'QC01', tractor_operation_lane: '01', planned_yard_position: '75C86K.3'
    }]}});
  });
  scenario('INPROGRESS', () => {
    if (!raw()) throw new Error('Load the raw scenario first. This uses the example DSCH-8 test rule.');
    const input = JSON.parse(editor.value);
    for (const row of input.recapObjs.recapObj) {
      row.mi_status_code = '8';
      row.source_revision = new Date().toISOString();
    }
    showDraft(input);
  });
  el('clone-job').onclick = () => {
    try {
      if (!raw()) return editCanonical(job => job.jobId = 'SIM-JOB-' + newId());
      const input = JSON.parse(editor.value);
      const key = newId();
      for (const row of input.recapObjs.recapObj) {
        row.assignment_id = key;
        row.source_revision = new Date().toISOString();
      }
      showDraft(input);
    } catch (error) { result(error.message); }
  };
  el('reset-job').onclick = () => { editor.value = ''; el('mapped-job').textContent = ''; draftChanged(); };
  async function submitJob(preview) {
    const data = await request('/simulate', {payload: editor.value, mode: snapshot.settings.mode,
      revision, preview, raw: raw(), token: submission, response: el('mock-response').value}, tosBase);
    el('mapped-job').textContent = JSON.stringify(data, null, 2);
    const id = data.receipt?.receiptId || (Array.isArray(data) && data.find(item => item.receiptId)?.receiptId);
    if (id) el('delivery-link').href = tosBase.replace(/tos$/, 'messages/') + id;
    result(preview ? 'Preview only. Check the mapping and any hold reasons below.' :
      id ? 'FOS receipt ' + id : 'See processing results below.');
  }
  el('preview-job').onclick = el('validate-job').onclick = async () => {
    try { await submitJob(true); } catch (error) { result(error.message); }
  };
  el('sim-session').addEventListener('submit', async event => {
    event.preventDefault();
    try { await request('/session',{vehicle:el('sim-vehicle').value,action:event.submitter.value}); result('Simulated session event accepted.'); await refresh(); }
    catch (error) { result(error.message); }
  });
  el('job-editor').addEventListener('submit', async event => {
    event.preventDefault();
    if (send.disabled) return;
    if (snapshot.settings.mode === 'REAL') {
      let summary = '';
      try {
        const job = JSON.parse(editor.value);
        const ids = raw() ? job.recapObjs.recapObj.map(row => row.che_carry)
          : job.jobState === 'DISPATCH' ? [job.vehicleId] : [];
        for (const id of new Set(ids)) {
          const v = snapshot.vehicles.find(item => item.origin === 'REAL' && item.vehicle_id === id);
          if (v?.current_pos) summary += '\n' + id + (v.last_known ? ' · LAST KNOWN ' : ' · ') +
            v.current_pos + ' · ' + new Date(v.observed).toLocaleString();
        }
      } catch { return result('Check the job JSON before sending.'); }
      if (!window.confirm('Send to ' + snapshot.settings.fms_url + '? FOS resolves dispatch fromPosition at submission.' + summary)) return;
    }
    sending = true; updateGate();
    try {
      await submitJob(false);
      await refresh();
    } catch (error) { result(error.message); }
    finally { sending = false; updateGate(); }
  });
  async function poll() { await refresh(); window.setTimeout(poll,1000); }
  poll();
})();
