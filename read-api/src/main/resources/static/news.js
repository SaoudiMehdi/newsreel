// Latest news (/news): the feed across all actors, grouped by day, and who's trending (ADR-0051).
(function () {
  "use strict";
  var CW = window.Newsreel, el = CW.el;
  var feed = document.getElementById("feed");
  var more = document.getElementById("more");
  var status = document.getElementById("status");
  var next = null, currentDay = null, currentList = null, shown = 0;

  function dayLabel(iso) {
    var d = new Date(iso.slice(0, 10) + "T00:00:00Z");
    return d.toLocaleDateString(undefined, { weekday: "long", day: "numeric", month: "long", year: "numeric", timeZone: "UTC" });
  }

  /** The actors an article names: subjects in bold, then mentions, each linking to its page. */
  function actorList(actors) {
    var p = el("p", "named");
    actors.forEach(function (a, i) {
      if (i > 0) p.appendChild(document.createTextNode(", "));
      var link = CW.actorLink(a.idActor, a.name || a.idActor, a.role === "subject" ? "subject" : "mention");
      p.appendChild(link);
    });
    return p;
  }

  function article(n) {
    var li = el("li", "item");
    var href = CW.safeLink(n.link);
    var title = href ? el("a", "headline", n.title) : el("span", "headline", n.title);
    if (href) { title.href = href; title.target = "_blank"; title.rel = "noopener noreferrer"; }
    li.appendChild(title);
    if (n.summary) li.appendChild(el("p", "standfirst", n.summary));   // ADR-0061: at most 240 characters, as text
    li.appendChild(el("span", "src", (n.source || "") + (n.publishedAt ? " · " + n.publishedAt.slice(11, 16) + " UTC" : "")));
    if (n.actors && n.actors.length) li.appendChild(actorList(n.actors));
    return li;
  }

  function append(news) {
    news.forEach(function (n) {
      var day = n.publishedAt ? n.publishedAt.slice(0, 10) : "";
      if (day !== currentDay) {
        currentDay = day;
        var section = el("section", "day");
        section.appendChild(el("h2", null, day ? dayLabel(n.publishedAt) : "Undated"));
        currentList = el("ul", "feed");
        section.appendChild(currentList);
        feed.appendChild(section);
      }
      currentList.appendChild(article(n));
    });
  }

  function load() {
    status.textContent = "Loading…";
    more.hidden = true;
    CW.getJson("/api/news?limit=20" + (next ? "&before=" + encodeURIComponent(next) : "")).then(function (page) {
      append(page.news);
      shown += page.count;
      next = page.next;
      more.hidden = !next;
      status.textContent = shown === 0 ? "No matched news yet." : "";
    }).catch(function (e) { status.textContent = "Couldn't load the news: " + e.message; });
  }

  CW.getJson("/api/trending?days=7&limit=12").then(function (t) {
    var list = document.getElementById("trending");
    if (t.actors.length === 0) { list.appendChild(el("li", "hint", "Nobody yet this week.")); return; }
    t.actors.forEach(function (a) {
      var li = el("li");
      li.appendChild(CW.actorLink(a.idActor, a.name || a.idActor, "chip"));
      li.lastChild.appendChild(el("span", "count", String(a.about + a.mentions)));
      li.lastChild.title = a.about + " about them, " + a.mentions + " mentioning them this week."
        + " Ranked by recent news, and by how unusual it is for them (ADR-0055).";
      list.appendChild(li);
    });
  }).catch(function () { document.getElementById("trending").appendChild(el("li", "hint", "Unavailable right now.")); });

  more.addEventListener("click", load);
  load();
})();
