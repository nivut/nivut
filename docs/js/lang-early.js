(function () {
  var l = null;
  try { l = window.localStorage.getItem("nivut-lang"); } catch (e) {}
  if (l !== "he" && l !== "en") {
    var n = (navigator.languages && navigator.languages[0]) || navigator.language || "";
    l = n.toLowerCase().indexOf("en") === 0 ? "en" : "he";
  }
  document.documentElement.setAttribute("lang", l);
  document.documentElement.setAttribute("dir", l === "en" ? "ltr" : "rtl");
})();
