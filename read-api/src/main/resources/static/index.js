// Born Today: actors born on a day, most notable first, with their latest news.
(function () {
  "use strict";
  var CW = window.Newsreel, el = CW.el;
  var list = document.getElementById("list");
  var status = document.getElementById("status");
  var day = document.getElementById("day");
  var inNews = document.getElementById("inNews");

  // Default to today in UTC, the API's notion of "today".
  day.value = new Date().toISOString().slice(0, 10);

  function actorCard(a) {
    var card = el("article", "actor");
    var who = el("div", "who");
    who.appendChild(CW.actorLink(a.idActor, a.name));
    var bits = [];
    if (a.birthDate) bits.push("born " + a.birthDate);
    if (a.deathDate) bits.push("died " + a.deathDate + (a.age != null ? " (aged " + a.age + ")" : ""));
    else if (a.age != null) bits.push(a.age + " today");
    if (a.sitelinks != null) bits.push(a.sitelinks + " Wikipedia pages");
    who.appendChild(el("span", "meta", bits.join(" · ")));
    card.appendChild(who);

    if (!a.news || a.news.length === 0) {
      card.appendChild(el("p", "none", "No news yet."));
      return card;
    }
    var ul = el("ul", "news");
    a.news.forEach(function (n) { ul.appendChild(CW.newsItem(n)); });
    card.appendChild(ul);
    return card;
  }

  function load() {
    var mmdd = day.value ? day.value.slice(5) : "";
    var url = "/api/born-today?newsPerActor=3&limit=100" + (mmdd ? "&date=" + encodeURIComponent(mmdd) : "")
            + (inNews.checked ? "&inNews=true" : "");
    status.textContent = "Loading…";
    CW.getJson(url).then(function (data) {
      list.replaceChildren();
      status.textContent = data.count + (inNews.checked ? " in the news" : " shown") + " of " + data.bornThatDay + " born on " + data.date;
      if (data.count === 0) {
        list.appendChild(el("p", "empty", inNews.checked
          ? "Nobody born on this day is in the news yet. Untick the box to see everyone."
          : "No actors born on this day in the index."));
        return;
      }
      data.actors.forEach(function (a) { list.appendChild(actorCard(a)); });
    }).catch(function (e) {
      status.textContent = "";
      list.replaceChildren(el("p", "error", "Couldn't load: " + e.message));
    });
  }

  document.getElementById("form").addEventListener("submit", function (e) { e.preventDefault(); load(); });
  load();

  // Dead letters are rare: show the count on the link so they get noticed (ADR-0044).
  fetch("/api/dead-letters?limit=1").then(function (r) { return r.ok ? r.json() : null; }).then(function (d) {
    if (!d) return;
    var link = document.getElementById("dlLink");
    link.textContent = "Dead letters (" + d.retained + ")";
    if (d.retained > 0) link.className = "navlink alert";
  }).catch(function () { /* the page works without it */ });
})();
