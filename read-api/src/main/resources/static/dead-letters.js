(function () {
  "use strict";
  var list = document.getElementById("list");
  var status = document.getElementById("status");
  var topic = document.getElementById("topic");

  function el(tag, cls, text) {
    var n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text != null) n.textContent = text;   // never as HTML: records and errors are untrusted text
    return n;
  }

  function shortClass(name) {
    return name ? name.substring(name.lastIndexOf(".") + 1) : "Error";
  }

  function commands(oldest) {
    var base = "docker compose run --rm actor-consumer DeadLetterReplayer";
    var args = (topic.value ? " --topic " + topic.value : "") + (oldest ? " --since " + oldest : "");
    document.getElementById("cmdDry").textContent = base + args + " --dry-run";
    document.getElementById("cmdRun").textContent = base + args;
  }

  function block(label, text) {
    var d = el("details");
    d.appendChild(el("summary", null, label));
    d.appendChild(el("pre", null, text == null ? "(none)" : text));
    return d;
  }

  function card(d) {
    var c = el("article", "letter");
    var head = el("div", "head");
    head.appendChild(el("span", "err", shortClass(d.exceptionClass)));
    head.appendChild(el("span", "msg", d.exceptionMessage || "(no message)"));
    c.appendChild(head);
    var meta = el("div", "meta");
    meta.appendChild(document.createTextNode((d.failedAt || "unknown time") + " · " + (d.consumerApp || "?") + " · "));
    meta.appendChild(el("code", null, d.originalTopic + "-" + d.originalPartition + "@" + d.originalOffset));
    meta.appendChild(document.createTextNode(" · key "));
    meta.appendChild(el("code", null, d.originalKey == null ? "(none)" : d.originalKey));
    c.appendChild(meta);
    c.appendChild(block("Original record", d.originalValue));
    c.appendChild(block("Stack trace", d.stackTrace));
    return c;
  }

  function load() {
    var url = "/api/dead-letters?limit=200" + (topic.value ? "&topic=" + encodeURIComponent(topic.value) : "");
    status.textContent = "Loading…";
    fetch(url).then(function (r) {
      return r.json().then(function (body) {
        if (!r.ok) throw new Error(body.error || ("HTTP " + r.status));
        return body;
      });
    }).then(function (data) {
      list.replaceChildren();
      status.textContent = data.count + " shown · " + data.retained + " kept in all";
      var letters = data.deadLetters;
      commands(letters.length ? letters[letters.length - 1].failedAt : null);
      if (letters.length === 0) {
        var e = el("div", "empty");
        e.appendChild(el("strong", null, "No dead letters" + (topic.value ? " from " + topic.value : "") + "."));
        e.appendChild(el("p", "meta", "Every record was processed."));
        list.appendChild(e);
        return;
      }
      letters.forEach(function (d) { list.appendChild(card(d)); });
    }).catch(function (e) {
      status.textContent = "";
      commands(null);
      list.replaceChildren(el("p", "error", "Couldn't load the dead letters: " + e.message));
    });
  }

  document.querySelectorAll("[data-copy]").forEach(function (b) {
    b.addEventListener("click", function () {
      var text = document.getElementById(b.getAttribute("data-copy")).textContent;
      (navigator.clipboard ? navigator.clipboard.writeText(text) : Promise.reject()).then(function () {
        b.textContent = "Copied";
        setTimeout(function () { b.textContent = "Copy"; }, 1500);
      }).catch(function () { b.textContent = "Select and copy"; });
    });
  });
  document.getElementById("form").addEventListener("submit", function (e) { e.preventDefault(); load(); });
  topic.addEventListener("change", load);
  load();
})();
