const poll = document.getElementById('tos-poll');
poll.addEventListener('submit', async event => {
  event.preventDefault();
  if (poll.getAttribute('aria-busy') === 'true') return;
  const data = new URLSearchParams(new FormData(poll));
  data.set('preview', event.submitter.value);
  const buttons = [...poll.querySelectorAll('button:not(:disabled)')];
  const output = document.getElementById('poll-output');
  poll.setAttribute('aria-busy', 'true');
  buttons.forEach(button => { button.disabled = true; });
  output.textContent = 'Querying eligible vehicles…';
  try {
    const response = await fetch(poll.action, {method: 'POST', body: data});
    if (response.redirected) {
      output.textContent = 'Your session has expired. Sign in again.';
      return;
    }
    output.textContent = JSON.stringify(await response.json(), null, 2);
  } catch {
    output.textContent = 'Unable to read the result. Refresh to check cycle status.';
  } finally {
    poll.removeAttribute('aria-busy');
    buttons.forEach(button => { button.disabled = false; });
  }
});
