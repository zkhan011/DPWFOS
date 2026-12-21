const search = document.getElementById('find-setting');
search.addEventListener('input', () => {
  const query = search.value.trim().toLowerCase();
  let found = 0;
  for (const group of document.querySelectorAll('.config-group')) {
    let matches = 0;
    const section = group.querySelector('summary').textContent.toLowerCase();
    for (const setting of group.querySelectorAll('.config-grid > div')) {
      setting.hidden = !(section + ' ' + setting.textContent.toLowerCase()).includes(query);
      if (!setting.hidden) matches++;
    }
    group.hidden = matches === 0;
    group.open = !!query && matches > 0;
    found += matches;
  }
  document.getElementById('setting-count').textContent = query ? found + ' matching settings' : '';
});
