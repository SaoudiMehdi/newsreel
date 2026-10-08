// On this day (/on-this-day?date=MM-DD): actors who died on a day, most notable first.
(function () {
  "use strict";
  var CW = window.Newsreel, el = CW.el;
  var list = document.getElementById("list");
  var status = document.getElementById("status");
  var day = document.getElementById("day");

  /** The day to show: ?date=MM-DD in this year, or today (UTC, like the API). */
  function initialDay() {
    var today = new Date().toISOString().slice(0, 10);
    var date = new URLSearchParams(window.location.search).get("date");
    if (date && /^(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])$/.test(date)) return today.slice(0, 5) + date;
    return today;
  }

  function ordinal(n) {
    var tens = n % 100, s = "th";
    if (tens < 11 || tens > 13) s = ["th", "st", "nd", "rd"][n % 10] || "th";
    return n + s;
  }

  /** 10th, 20th… and the 25th and 75th: the anniversaries worth pointing out. */
  function isRound(years) { return years > 0 && (years % 10 === 0 || years % 25 === 0); }

  function person(a) {
    var li = el("li");
    li.appendChild(CW.actorLink(a.idActor, a.name));
    var bits = [];
    if (a.deathDate) bits.push("died " + a.deathDate.slice(0, 4));
    if (a.ageAtDeath != null) bits.push("aged " + a.ageAtDeath);
    if (a.yearsAgo > 0) bits.push(a.yearsAgo === 1 ? "1 year ago" : a.yearsAgo + " years ago");
    li.appendChild(el("span", "meta", bits.join(" · ")));
    if (isRound(a.yearsAgo)) li.appendChild(el("span", "anniversary", ordinal(a.yearsAgo) + " anniversary"));
    return li;
  }

  function load() {
    var mmdd = day.value ? day.value.slice(5) : "";
    status.textContent = "Loading…";
    CW.getJson("/api/on-this-day?limit=100" + (mmdd ? "&date=" + encodeURIComponent(mmdd) : "")).then(function (data) {
      list.replaceChildren();
      status.textContent = data.count + " shown of " + data.diedThatDay + " who died on " + data.date;
      if (data.count === 0) {
        list.appendChild(el("p", "empty", "No actors in the index died on this day."));
        return;
      }
      var ul = el("ul", "people");
      data.actors.forEach(function (a) { ul.appendChild(person(a)); });
      list.appendChild(ul);
    }).catch(function (e) {
      status.textContent = "";
      list.replaceChildren(el("p", "error", "Couldn't load: " + e.message));
    });
  }

  day.value = initialDay();
  document.getElementById("form").addEventListener("submit", function (e) {
    e.preventDefault();
    // Keep the day in the address, so the page can be shared or reloaded as it is.
    if (day.value) window.history.replaceState(null, "", "?date=" + day.value.slice(5));
    load();
  });
  load();
})();
