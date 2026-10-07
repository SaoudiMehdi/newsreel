// This week (/week?from=MM-DD): seven days of birthdays, most notable first.
(function () {
  "use strict";
  var CW = window.Newsreel, el = CW.el;
  var days = document.getElementById("days");
  var status = document.getElementById("status");
  var year = new Date().getUTCFullYear();

  /** The week's first day as a UTC date: ?from=MM-DD, or today (UTC, like the API). */
  function startDate() {
    var from = new URLSearchParams(window.location.search).get("from");
    var today = new Date();
    if (from && /^(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])$/.test(from)) {
      return new Date(Date.UTC(year, +from.slice(0, 2) - 1, +from.slice(3, 5)));
    }
    return new Date(Date.UTC(today.getUTCFullYear(), today.getUTCMonth(), today.getUTCDate()));
  }

  function mmdd(d) { return d.toISOString().slice(5, 10); }

  function label(monthDay) {
    var d = new Date(Date.UTC(year, +monthDay.slice(0, 2) - 1, +monthDay.slice(3, 5)));
    return d.toLocaleDateString(undefined, { weekday: "long", day: "numeric", month: "long", timeZone: "UTC" });
  }

  function dayBlock(d) {
    var section = el("section", "day");
    var h2 = el("h2", null, label(d.date));
    h2.appendChild(el("span", "count", d.bornThatDay + " born that day"));
    section.appendChild(h2);
    if (d.actors.length === 0) {
      section.appendChild(el("p", "empty", "No actors born on this day in the index."));
      return section;
    }
    var ul = el("ul", "people");
    d.actors.forEach(function (a) {
      var li = el("li");
      li.appendChild(CW.actorLink(a.idActor, a.name));
      var bits = [];
      if (a.birthDate) bits.push(a.birthDate.slice(0, 4));
      if (a.deathDate) bits.push("died " + a.deathDate.slice(0, 4));
      li.appendChild(el("span", "meta", bits.join(" · ")));
      ul.appendChild(li);
    });
    section.appendChild(ul);
    return section;
  }

  function go(offsetDays) {
    var d = startDate();
    d.setUTCDate(d.getUTCDate() + offsetDays);
    window.location.search = "?from=" + mmdd(d);
  }

  var start = startDate();
  status.textContent = "Loading…";
  CW.getJson("/api/birthdays?days=7&perDay=8&from=" + mmdd(start)).then(function (data) {
    days.replaceChildren();
    data.byDay.forEach(function (d) { days.appendChild(dayBlock(d)); });
    status.textContent = "";
  }).catch(function (e) {
    status.textContent = "";
    days.replaceChildren(el("p", "error", "Couldn't load: " + e.message));
  });

  document.getElementById("prev").addEventListener("click", function () { go(-7); });
  document.getElementById("next").addEventListener("click", function () { go(7); });
})();
