const poll = document.getElementById('tos-poll');
poll.addEventListener('submit', async event => {
  event.preventDefault();
  if (event.submitter.value === 'true') {
    source.value = 'real';
    mode();
    byId('test-jobs').scrollIntoView();
    if (!runTest.disabled) testForm.requestSubmit();
    return;
  }
  if (!window.confirm('Process live TOS jobs? Eligible jobs can be queued for real FMS delivery.')) return;
  if (poll.getAttribute('aria-busy') === 'true') return;
  const data = new URLSearchParams(new FormData(poll));
  data.set('preview', event.submitter.value);
  data.set('details', 'true');
  const buttons = [...poll.querySelectorAll('button:not(:disabled)')];
  const output = document.getElementById('poll-output');
  poll.setAttribute('aria-busy', 'true');
  buttons.forEach(button => { button.disabled = true; });
  output.textContent = 'Querying eligible vehicles...';
  try {
    const response = await fetch(poll.action, {method: 'POST', body: data});
    if (response.redirected) {
      output.textContent = 'Your session has expired. Sign in again.';
      return;
    }
    const result = await response.json();
    if (!response.ok) {
      output.textContent = result.error || result.message || result.code || ('Polling failed (HTTP ' + response.status + ').');
    } else if (!result.vehiclesQueried) {
      output.textContent = 'No eligible vehicles. Log in an approved vehicle from FMS and try again.';
    } else {
      const summary = 'Vehicles queried: ' + result.vehiclesQueried + '. TOS rows received: ' + result.rowsReceived + '.';
      output.textContent = result.results.length ? summary + '\n' + JSON.stringify(result.results, null, 2) : summary;
    }
  } catch {
    output.textContent = 'Unable to read the result. Refresh to check cycle status.';
  } finally {
    poll.removeAttribute('aria-busy');
    buttons.forEach(button => { button.disabled = false; });
  }
});

document.getElementById('manual-position')?.addEventListener('submit', async event => {
  event.preventDefault();
  const form = event.currentTarget;
  const data = new URLSearchParams(new FormData(form));
  const output = document.getElementById('position-result');
  if (!window.confirm(`Confirm ${data.get('vehicle')} is now at ${data.get('currentPos')}? This can release waiting jobs.`)) return;
  try {
    const response = await fetch(form.action, {method: 'POST', body: data});
    if (response.redirected) return void (output.textContent = 'Sign in again to confirm the position.');
    const result = await response.json();
    if (!response.ok) {
      output.textContent = result.error || 'Position could not be confirmed.';
      return;
    }
    location.hash = 'positions';
    location.reload();
  } catch {
    output.textContent = 'Unable to verify the result. Refresh before trying again.';
  }
});

const mappingForm = document.getElementById('location-mapping');
mappingForm.elements.type.addEventListener('change', () => {
  mappingForm.elements.bay.required = mappingForm.elements.type.value === 'YARD';
});
mappingForm.addEventListener('submit', async event => {
  event.preventDefault();
  const output = document.getElementById('mapping-result');
  const data = new URLSearchParams(new FormData(mappingForm));
  const button = mappingForm.querySelector('button');
  button.disabled = true;
  try {
    const response = await fetch(mappingForm.action, {method: 'POST', body: data});
    if (response.redirected) {
      output.textContent = 'Sign in again to approve the mapping.';
      return;
    }
    const result = await response.json();
    if (!response.ok) {
      output.textContent = result.error === 'LOCATION_ALREADY_MAPPED'
        ? 'This position already has a mapping. Existing mappings cannot be overwritten here.'
        : 'Check the position key, crane or block ID, bay and lane. ' + (result.error || '');
      return;
    }
    location.replace(location.pathname + '#positions');
    if (!location.search) location.reload();
  } catch {
    output.textContent = 'Unable to verify the result. Refresh and check approved mappings.';
  } finally {
    button.disabled = false;
  }
});
const byId = id => document.getElementById(id);
const testForm = byId('preview-form'), runTest = byId('run-preview');
const source = byId('preview-source'), rules = byId('test-rules'), summary = byId('test-summary');
const selectJob = byId('assignment-list'), comparison = byId('comparison');
let assignments = [];
const display = value => value == null ? '—' : typeof value === 'object' ? JSON.stringify(value) : String(value);

function showJob() {
  const job = assignments[Number(selectJob.value)];
  if (!job) return;
  const data = job.payload, rows = job.sourceRows || [], keys = job.mapping;
  byId('source-json').textContent = JSON.stringify({recapObjs: {recapObj: rows}}, null, 2);
  const draft = data && job.status === 'HOLD_FOR_REVIEW';
  byId('target-label').textContent = draft ? 'Draft only · Dispatch blocked' : 'FMS input · VehicleJob';
  const reason = draft ? 'Incomplete preview. ' + job.reason + '. No job queued.' : job.reason || ({UNCHANGED: 'Already processed. No new message is due.',
    INPROGRESS: 'FOS tracks this stage without sending a job.'})[job.status] || '';
  const previous = byId('last-receipt');
  previous.hidden = !job.receiptId;
  if (job.receiptId) previous.href = previous.dataset.base + encodeURIComponent(job.receiptId);
  byId('test-reason').hidden = !reason;
  byId('test-reason').textContent = reason;
  byId('target-json').textContent = data ? JSON.stringify(data, null, 2) : 'No outgoing VehicleJob.';
  byId('trace').hidden = !data || !keys;
  const body = byId('mapping-table');
  body.replaceChildren();
  if (!data || !keys) return;
  const add = (...values) => {
    const tr = body.insertRow();
    for (const value of values) tr.insertCell().textContent = display(value);
  };
  const first = rows[0];
  add(keys.assignment, job.sourceId, 'jobId', data.jobId ?? 'Pending approval');
  add(keys.revision, first[keys.revision], 'Source revision', keys.sourceTime || 'Passed');
  add('che_carry', first.che_carry, 'vehicleId', data.vehicleId);
  add(keys.priority, first[keys.priority], 'seqNo', data.seqNo);
  add('move_type', first.move_type, 'jobType', data.jobType);
  add('operation_visit', first.operation_visit, 'vesselVisit', data.vesselVisit);
  add('Move and status', [first.move_type, first.mi_status_code ?? first.mis_status_code, first.crane_job_status].filter(Boolean).join(' · '),
    'jobAction / jobState', data.jobAction + ' / ' + data.jobState);
  if (data.msgId) add('FOS generated', 'Preview', 'msgId', data.msgId);
  if (data.eventTimestamp) add('FOS clock', 'UTC', 'eventTimestamp', data.eventTimestamp);
  data.jobDetails.forEach((detail, i) => {
    const row = rows[i], c = detail.container;
    const field = (name, input, key, output) => add(name, input, 'jobDetails[' + i + '].' + key, output);
    field('container_number', row.container_number, 'container.cntrNo', c.cntrNo);
    field('container_type', row.container_type, 'container.cntrIso', c.cntrIso);
    field('gross_weight_in_mt × 1,000', row.gross_weight_in_mt, 'container.weight (kg)', c.weight);
    field('on_truck_position', row.on_truck_position ?? 'missing', 'container.vehiclePos', c.vehiclePos);
    field('Position key', keys.position, 'fromPosition', detail.fromPosition);
    field(keys.destination + ' + tractor_operation_lane', [row[keys.destination], row.tractor_operation_lane], 'toPosition', detail.toPosition);
    field('quay_crane', row.quay_crane, 'pow', detail.pow);
    field('mi_is_pier_twin', row.mi_is_pier_twin, 'twinFlag', detail.twinFlag);
    field('Cone plan setting', 'Rules ' + keys.version, 'conePlan', detail.conePlan);
  });
}
selectJob.onchange = showJob;
function resetResults() {
  assignments = [];
  comparison.hidden = true;
  summary.textContent = '';
}
function mode() {
  resetResults();
  const real = source.value === 'real';
  byId('test-edit').hidden = byId('rule-picker').hidden = real;
  byId('real-help').hidden = !real;
  byId('test-input').disabled = byId('test-position').disabled = real;
  runTest.textContent = real ? 'Preview real TOS' : 'Preview simulated TOS';
  runTest.disabled = real && runTest.dataset.real !== 'true';
  byId('rules-help').textContent = rules.value === 'example'
    ? 'Example rules use QC01. Switch to active rules to test your configured mappings.'
    : 'Use an approved position key. The same test position applies to every row. No login or stored position is changed.';
}
source.onchange = rules.onchange = mode;
testForm.oninput = resetResults;
async function example() {
  resetResults();
  try {
    const reply = await fetch(testForm.dataset.example, {cache: 'no-store'});
    if (!reply.ok || reply.redirected) throw new Error();
    const sample = await reply.json();
    const move = byId('test-move').value;
    sample.recapObjs.recapObj[0].move_type = move;
    sample.recapObjs.recapObj[0].mi_status_code = move === 'DSCH' ? '7' : '2';
    byId('test-input').value = JSON.stringify(sample, null, 2);
    rules.value = 'example';
    byId('test-position').value = 'QC01';
    mode();
  } catch { summary.textContent = 'Could not load the example. Check the admin session or paste a Recap response.'; }
}
byId('reset-test').onclick = example;
testForm.onsubmit = async event => {
  event.preventDefault();
  resetResults();
  const real = source.value === 'real';
  const params = new URLSearchParams(new FormData(real ? poll : testForm));
  if (real) { params.set('preview', 'true'); params.set('details', 'true'); }
  const controls = [...testForm.elements].filter(el => !el.disabled);
  controls.forEach(el => el.disabled = true);
  summary.textContent = real ? 'Reading Recap for eligible vehicles…' : 'Mapping test rows…';
  try {
    const response = await fetch(real ? poll.action : testForm.action, {method: 'POST', body: params});
    if (response.redirected) throw new Error('Sign in again to run a preview.');
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || data.message || data.code || 'Preview failed.');
    assignments = data.results;
    const count = assignments.filter(job => job.status === "MAPPED").length;
    const total = (n, name) => n + ' ' + name + (n === 1 ? '' : 's');
    summary.textContent = (real ? 'Real TOS · ' + total(data.vehiclesQueried, 'vehicle') : 'Simulated TOS · ' + rules.value + ' rules') +
      ' · ' + total(data.rowsReceived, 'row') + ' · ' + total(count, 'proposed job') + ' · ' +
      assignments.filter(job => job.status === 'HOLD_FOR_REVIEW').length + ' held · Nothing sent';
    if (real && !data.vehiclesQueried) summary.textContent += '. Log in an approved vehicle first.';
    selectJob.replaceChildren();
    assignments.forEach((job, i) => selectJob.add(new Option([job.vehicleId, job.sourceId, job.status].filter(Boolean).join(' · '), i)));
    comparison.hidden = !assignments.length;
    showJob();
    summary.scrollIntoView({block: "start"});
  } catch (error) { summary.textContent = error.message; }
  finally { controls.forEach(el => el.disabled = false); }
};
mode();
example();
