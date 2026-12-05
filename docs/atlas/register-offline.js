(() => {
  if (!('serviceWorker' in navigator) || !/^https?:$/.test(location.protocol)) return;
  const status = document.getElementById('offline-status');
  navigator.serviceWorker.register('./service-worker.js')
    .then(() => navigator.serviceWorker.ready)
    .then(() => {
      if (status) status.hidden = false;
    })
    .catch(error => console.warn('Nodes Atlas offline cache could not be installed.', error));
})();
