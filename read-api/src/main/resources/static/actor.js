// Actor page (/actors/Q36301): profile, external links and the full news timeline.
(function () {
  "use strict";
  var CW = window.Newsreel, el = CW.el;
  var id = window.location.pathname.split("/").pop();
  var news = document.getElementById("news");
  var more = document.getElementById("more");
  var status = document.getElementById("status");
  var role = "", next = null, shown = 0;

  function fail(message) {
    document.getElementById("name").textContent = message;
    document.title = message + " · Newsreel";
    document.getElementById("tabs").hidden = true;
  }

  if (!/^Q\d{1,12}$/.test(id)) { fail("Unknown actor"); return; }

  function external(href, label) {
    var a = el("a", null, label);
    a.href = href; a.target = "_blank"; a.rel = "noopener noreferrer";
    return a;
  }

  CW.getJson("/api/actors/" + id).then(function (a) {
    document.getElementById("name").textContent = a.name;
    document.title = a.name + " · Newsreel";
    if (a.description) {   // Wikidata's, e.g. "American actress (born 1982)"
      var description = document.getElementById("description");
      description.textContent = a.description;
      description.hidden = false;
    }
    var facts = [];
    if (a.birthDate) facts.push("Born " + a.birthDate);
    if (a.deathDate) facts.push("died " + a.deathDate + (a.age != null ? ", aged " + a.age : ""));
    else if (a.age != null) facts.push(a.age + " years old");
    if (a.sitelinks != null) facts.push(a.sitelinks + " Wikipedia pages");
    document.getElementById("facts").textContent = facts.join(" · ");

    var links = document.getElementById("links");
    links.appendChild(external("https://www.wikidata.org/wiki/" + a.idActor, "Wikidata"));
    if (/^nm\d+$/.test(a.imdbId || "")) links.appendChild(external("https://www.imdb.com/name/" + a.imdbId + "/", "IMDb"));
    if (/^\d+$/.test(a.tmdbId || "")) links.appendChild(external("https://www.themoviedb.org/person/" + a.tmdbId, "TMDB"));
  }).catch(function (e) {
    fail(e.status === 404 ? "No actor " + id : "Couldn't load this actor");
  });

  function load(reset) {
    if (reset) { news.replaceChildren(); next = null; shown = 0; }
    var url = "/api/actors/" + id + "/news?limit=20" + (role ? "&role=" + role : "")
            + (next ? "&before=" + encodeURIComponent(next) : "");
    status.textContent = "Loading…";
    more.hidden = true;
    CW.getJson(url).then(function (page) {
      page.news.forEach(function (n) { news.appendChild(CW.newsItem(n)); });
      shown += page.count;
      next = page.next;
      more.hidden = !next;
      status.textContent = shown === 0 ? "No news yet." : shown + (next ? " shown" : " in all");
    }).catch(function (e) { status.textContent = "Couldn't load the news: " + e.message; });
  }

  document.getElementById("tabs").addEventListener("click", function (e) {
    var b = e.target.closest("button[data-role]");
    if (!b) return;
    role = b.getAttribute("data-role");
    document.querySelectorAll("#tabs button").forEach(function (x) {
      x.setAttribute("aria-pressed", x === b ? "true" : "false");
    });
    load(true);
  });
  more.addEventListener("click", function () { load(false); });
  load(true);
})();
