const poll = document.getElementById('tos-poll');
poll.addEventListener('submit', async event => {
  event.preventDefault();
  const data = new URLSearchParams(new FormData(poll));
  data.set('preview', event.submitter.value);
  const output = document.getElementById('poll-output');
  output.textContent = 'Querying eligible vehicles…';
  try {
    const response = await fetch(poll.action, {method: 'POST', body: data});
    output.textContent = JSON.stringify(await response.json(), null, 2);
  } catch {
    output.textContent = 'Unable to read the result. Refresh to check cycle status.';
  }
});
