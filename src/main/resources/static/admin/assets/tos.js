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
