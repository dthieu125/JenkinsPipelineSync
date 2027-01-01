(() => {
    const input = document.getElementById('sync-filter');
    function filter() {
        const rows = Array.from(document.querySelectorAll('#sync-links tbody tr')).filter(row => {
            row.hidden = !row.textContent.toLowerCase().includes(input.value.toLowerCase());
            return !row.hidden;
        });
        const unique = i => new Set(rows.map(row => row.cells[i].textContent)).size;
        const counts = ['Online', 'Unstable', 'Offline', 'Conflict', 'Pending', 'Error'].map(state =>
            state + ' ' + rows.filter(row => [3,4].some(i => row.cells[i].textContent === state)).length);
        document.getElementById('sync-count').textContent = [
            'Jobs ' + unique(0), 'Devices ' + unique(1), 'Connections ' + rows.length, counts.join('   ·   ')
        ].join('   ·   ');
    }
    input.addEventListener('input', filter);
    document.getElementById('sync-refresh').addEventListener('click', () => location.reload());
    filter();
})();
