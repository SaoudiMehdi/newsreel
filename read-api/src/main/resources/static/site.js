// Shared by every page: safe DOM helpers and the header's actor search (ADR-0050).
// Text from feeds and Wikidata is only ever inserted as text (textContent), never as HTML.
(function () {
  "use strict";

  function el(tag, cls, text) {
    var n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text != null) n.textContent = text;
    return n;
  }

  /** http(s) URLs only: anything else (javascript:, data:) is refused. */
  function safeLink(href) {
    try {
      var u = new URL(href, window.location.origin);
      return (u.protocol === "https:" || u.protocol === "http:") ? u.href : null;
    } catch (e) { return null; }
  }

  /** A link to an actor's page; the id is checked so a bad value can't build another URL. */
  function actorLink(id, name, cls) {
    var a = el("a", cls || "name", name);
    if (/^Q\d{1,12}$/.test(id)) a.href = "/actors/" + id;
    return a;
  }

  function getJson(url) {
    return fetch(url).then(function (r) {
      return r.json().then(function (body) {
        if (!r.ok) { var e = new Error(body.error || ("HTTP " + r.status)); e.status = r.status; throw e; }
        return body;
      });
    });
  }

  /** One news line: role badge, headline linking to the publisher, source and date. */
  function newsItem(n) {
    var li = el("li");
    var role = n.role === "subject" || n.role === "mentioned" ? n.role : "mentioned";
    li.appendChild(el("span", "role " + role, role === "subject" ? "About" : "Mentions"));
    var href = safeLink(n.link);
    var title = href ? el("a", null, n.title) : el("span", null, n.title);
    if (href) { title.href = href; title.target = "_blank"; title.rel = "noopener noreferrer"; }
    li.appendChild(title);
    li.appendChild(el("span", "src", (n.source || "") + (n.publishedAt ? " · " + n.publishedAt.slice(0, 10) : "")));
    return li;
  }

  /** Marks the current page in the header navigation. */
  function markCurrentPage() {
    document.querySelectorAll(".nav a").forEach(function (a) {
      if (a.getAttribute("href") === window.location.pathname) a.setAttribute("aria-current", "page");
    });
  }

  /** The header search box: suggestions as you type, keyboard navigation, Enter opens. */
  function searchBox() {
    var input = document.getElementById("search");
    var list = document.getElementById("searchResults");
    if (!input || !list) return;
    var timer = null, seq = 0, selected = -1;

    function items() { return list.querySelectorAll("li[data-href]"); }
    function close() { list.hidden = true; input.setAttribute("aria-expanded", "false"); selected = -1; }
    function open() { list.hidden = false; input.setAttribute("aria-expanded", "true"); }
    function select(i) {
      var all = items();
      if (all.length === 0) return;
      selected = (i + all.length) % all.length;
      all.forEach(function (li, j) { li.setAttribute("aria-selected", j === selected ? "true" : "false"); });
      input.setAttribute("aria-activedescendant", all[selected].id);
    }

    function show(data) {
      list.replaceChildren();
      if (data.actors.length === 0) {
        list.appendChild(el("li", "hint", "No actor matches “" + data.query + "”"));
      } else if (data.approximate) {
        list.appendChild(el("li", "hint", "No exact match. Close spellings:"));
      }
      data.actors.forEach(function (a, i) {
        var li = el("li");
        li.id = "result-" + i;
        li.setAttribute("role", "option");
        var link = actorLink(a.idActor, null, null);
        link.appendChild(el("span", null, a.name));
        // Who this is: the description ("American actress (born 1982)"), else the birth year.
        link.appendChild(el("span", "year", a.description || (a.birthDate ? a.birthDate.slice(0, 4) : "")));
        li.appendChild(link);
        li.setAttribute("data-href", link.getAttribute("href") || "");
        list.appendChild(li);
      });
      open();
    }

    input.addEventListener("input", function () {
      clearTimeout(timer);
      var q = input.value.trim();
      if (q.length < 2) { seq++; close(); return; }   // seq++: an answer still in flight is now stale
      timer = setTimeout(function () {
        var mine = ++seq;
        getJson("/api/search?limit=8&q=" + encodeURIComponent(q)).then(function (data) {
          if (mine === seq) show(data);     // an older, slower answer never overwrites a newer one
        }).catch(function () { if (mine === seq) close(); });
      }, 180);
    });

    input.addEventListener("keydown", function (e) {
      if (e.key === "ArrowDown") { e.preventDefault(); if (list.hidden) return; select(selected + 1); }
      else if (e.key === "ArrowUp") { e.preventDefault(); if (list.hidden) return; select(selected - 1); }
      else if (e.key === "Escape") { close(); }
      else if (e.key === "Enter") {
        var all = items();
        var target = all[selected >= 0 ? selected : 0];
        if (!list.hidden && target && target.getAttribute("data-href")) {
          e.preventDefault();
          window.location.href = target.getAttribute("data-href");
        }
      }
    });

    document.addEventListener("click", function (e) {
      if (!list.contains(e.target) && e.target !== input) close();
    });
  }

  window.Newsreel = { el: el, safeLink: safeLink, actorLink: actorLink, getJson: getJson, newsItem: newsItem };
  markCurrentPage();
  searchBox();
})();
