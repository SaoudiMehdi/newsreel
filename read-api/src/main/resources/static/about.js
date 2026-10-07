// About page: live figures from /api/status.
(function () {
  "use strict";
  var live = document.getElementById("live");
  window.Newsreel.getJson("/api/status").then(function (s) {
    if (!s.actorsIndexedAt) {
      live.textContent = "The actor index is loading; search works in a minute.";
      return;
    }
    var at = new Date(s.actorsIndexedAt);
    live.textContent = s.actorsIndexed.toLocaleString() + " actors indexed, last refreshed "
      + at.toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" }) + ". Today is "
      + s.today + " (UTC).";
  }).catch(function () { live.textContent = "Live figures unavailable right now."; });
})();
