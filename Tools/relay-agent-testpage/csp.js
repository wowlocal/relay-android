var n = 0;
document.getElementById('b').addEventListener('click', function () { n++; document.getElementById('count').textContent = 'Clicks: ' + n; });
document.getElementById('settings').addEventListener('click', function () { document.getElementById('picked').textContent = 'Picked: Settings'; });
