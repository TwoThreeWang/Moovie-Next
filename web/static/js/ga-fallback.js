(function () {
  var gaId = 'G-BQVD2L78NJ';
  var exists = document.querySelector('script[src*="/mg/gtag/js"]') || window.google_tag_manager;
  if (!exists) {
    var s = document.createElement('script');
    s.async = true;
    s.src = '/mg/gtag/js?id=' + gaId;
    document.head.appendChild(s);

    window.dataLayer = window.dataLayer || [];
    window.gtag = window.gtag || function () { dataLayer.push(arguments); };
    gtag('js', new Date());
    gtag('config', gaId);
  }
})();
