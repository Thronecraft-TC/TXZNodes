(() => {
  const search = document.querySelector('#command-search');
  const status = document.querySelector('#match-count');
  const tables = [...document.querySelectorAll('main table')];
  const headings = [...document.querySelectorAll('main h2, main h3, main h4')];
  search.addEventListener('input', () => {
    const terms = search.value.toLowerCase().trim().split(/\s+/).filter(Boolean);
    let count = 0;
    for (const table of tables) {
      let matches = 0;
      for (const row of table.querySelectorAll('tbody tr')) {
        const text = row.textContent.toLowerCase();
        row.hidden = !terms.every(term => text.includes(term));
        if (!row.hidden) matches++;
      }
      table.hidden = !!terms.length && matches === 0;
      count += matches;
    }
    for (const heading of headings) {
      let next = heading.nextElementSibling;
      const level = Number(heading.tagName.slice(1));
      let hasMatch = false;
      while (next && (!/^H[1-6]$/.test(next.tagName) || Number(next.tagName.slice(1)) > level)) {
        if (next.tagName === 'TABLE' && !next.hidden) hasMatch = true;
        next = next.nextElementSibling;
      }
      heading.hidden = !!terms.length && !hasMatch;
    }
    status.hidden = !terms.length;
    status.textContent = count + (count === 1 ? ' matching entry' : ' matching entries');
  });
})();
