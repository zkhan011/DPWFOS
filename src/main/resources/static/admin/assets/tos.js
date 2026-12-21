const poll = document.getElementById('tos-poll');
poll.addEventListener('submit', async event => {
  event.preventDefault();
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
      output.textContent = result.message || result.code || ('Polling failed (HTTP ' + response.status + ').');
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
