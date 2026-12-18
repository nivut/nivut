(function () {
  "use strict";

  var STORAGE_KEY = "nivut-lang";
  var root = document.documentElement;

  var META = {
    he: {
      dir: "rtl",
      title: "מיקוד – שימוש עם כיוון | אפליקציית סינון ונעילה חינמית לאנדרואיד",
      desc: "מיקוד: אפליקציה חינמית לסינון ונעילת טלפון אנדרואיד. עובדת בלי אינטרנט, בלי חשבון ובלי שרת.",
      toggle: "English",
      toggleLabel: "Switch to English",
      copy: "העתקה",
      copied: "הועתק ✓"
    },
    en: {
      dir: "ltr",
      title: "Mikud – Use with direction | Free filtering and lock app for Android",
      desc: "Mikud: a free app that filters and locks an Android phone. Works offline, with no account and no server.",
      toggle: "עברית",
      toggleLabel: "החלפה לעברית",
      copy: "Copy",
      copied: "Copied ✓"
    }
  };

  function readSaved() {
    try { return window.localStorage.getItem(STORAGE_KEY); } catch (e) { return null; }
  }

  function save(lang) {
    try { window.localStorage.setItem(STORAGE_KEY, lang); } catch (e) { /* storage unavailable */ }
  }

  function detect() {
    var saved = readSaved();
    if (saved === "he" || saved === "en") return saved;
    var nav = (navigator.languages && navigator.languages[0]) || navigator.language || "";
    return nav.toLowerCase().indexOf("en") === 0 ? "en" : "he";
  }

  function apply(lang) {
    var m = META[lang];
    root.setAttribute("lang", lang);
    root.setAttribute("dir", m.dir);
    document.title = m.title;
    var d = document.querySelector('meta[name="description"]');
    if (d) d.setAttribute("content", m.desc);
    var btn = document.getElementById("lang-toggle");
    if (btn) {
      btn.textContent = m.toggle;
      btn.setAttribute("aria-label", m.toggleLabel);
      btn.setAttribute("lang", lang === "he" ? "en" : "he");
    }
    var copies = document.querySelectorAll(".copy-btn");
    for (var i = 0; i < copies.length; i++) {
      copies[i].textContent = m.copy;
    }
  }

  function addCopyButtons() {
    var boxes = document.querySelectorAll(".codebox");
    for (var i = 0; i < boxes.length; i++) {
      (function (box) {
        var pre = box.querySelector("pre");
        if (!pre) return;
        var b = document.createElement("button");
        b.type = "button";
        b.className = "copy-btn";
        b.addEventListener("click", function () {
          var text = pre.textContent.replace(/\s+$/, "");
          var lang = root.getAttribute("lang") === "en" ? "en" : "he";
          var done = function () {
            b.textContent = META[lang].copied;
            setTimeout(function () { b.textContent = META[lang].copy; }, 1800);
          };
          if (navigator.clipboard && window.isSecureContext) {
            navigator.clipboard.writeText(text).then(done, function () { fallbackCopy(text); done(); });
          } else {
            fallbackCopy(text);
            done();
          }
        });
        box.appendChild(b);
      })(boxes[i]);
    }
  }

  function fallbackCopy(text) {
    var ta = document.createElement("textarea");
    ta.value = text;
    ta.setAttribute("readonly", "");
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand("copy"); } catch (e) { /* ignore */ }
    document.body.removeChild(ta);
  }

  addCopyButtons();
  apply(detect());

  var toggle = document.getElementById("lang-toggle");
  if (toggle) {
    toggle.addEventListener("click", function () {
      var next = root.getAttribute("lang") === "en" ? "he" : "en";
      save(next);
      apply(next);
    });
  }
})();
