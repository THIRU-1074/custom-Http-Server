(function () {
  "use strict";

  var reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  var timers = [];
  var observers = [];

  function later(fn, ms) {
    timers.push(setTimeout(fn, ms));
  }

  function teardown() {
    timers.forEach(clearTimeout);
    timers = [];
    observers.forEach(function (o) { o.disconnect(); });
    observers = [];
  }

  function rotateWords(el) {
    var words = (el.getAttribute("data-words") || "").split("|").filter(Boolean);
    if (words.length < 2) return;
    var w = 0;
    var i = words[0].length;
    var deleting = true;

    function tick() {
      var word = words[w];
      if (deleting) {
        i -= 1;
        el.textContent = word.slice(0, i);
        if (i <= 0) {
          deleting = false;
          w = (w + 1) % words.length;
        }
        later(tick, 38);
      } else {
        var next = words[w];
        i += 1;
        el.textContent = next.slice(0, i);
        if (i >= next.length) {
          deleting = true;
          later(tick, 2100);
        } else {
          later(tick, 70);
        }
      }
    }

    later(tick, 2400);
  }

  function typeCode(blocks) {
    var queue = blocks.map(function (block) {
      var walker = document.createTreeWalker(block, NodeFilter.SHOW_TEXT);
      var nodes = [];
      while (walker.nextNode()) {
        nodes.push({ node: walker.currentNode, text: walker.currentNode.nodeValue });
      }
      nodes.forEach(function (n) { n.node.nodeValue = ""; });
      return { block: block, nodes: nodes };
    });

    var b = 0;
    var n = 0;
    var c = 0;

    function step() {
      if (b >= queue.length) return;
      var item = queue[b];
      item.block.classList.add("is-typing");
      if (n >= item.nodes.length) {
        item.block.classList.remove("is-typing");
        b += 1;
        n = 0;
        c = 0;
        later(step, 420);
        return;
      }
      var cur = item.nodes[n];
      c += 1;
      cur.node.nodeValue = cur.text.slice(0, c);
      if (c >= cur.text.length) {
        n += 1;
        c = 0;
      }
      var ch = cur.text.charAt(c - 1);
      later(step, ch === "\n" ? 110 : 18 + Math.random() * 26);
    }

    later(step, 650);
  }

  function countUp(el) {
    var target = parseInt(el.getAttribute("data-count"), 10);
    var prefix = el.getAttribute("data-prefix") || "";
    var suffix = el.getAttribute("data-suffix") || "";
    if (isNaN(target)) return;
    var start = null;
    var duration = 1400;

    function frame(ts) {
      if (start === null) start = ts;
      var t = Math.min(1, (ts - start) / duration);
      var eased = 1 - Math.pow(1 - t, 3);
      el.textContent = prefix + Math.round(target * eased).toLocaleString("en-US") + suffix;
      if (t < 1) requestAnimationFrame(frame);
    }

    requestAnimationFrame(frame);
  }

  function onView(elements, fn, options) {
    if (!("IntersectionObserver" in window)) {
      elements.forEach(fn);
      return;
    }
    var io = new IntersectionObserver(function (entries) {
      entries.forEach(function (entry) {
        if (entry.isIntersecting) {
          fn(entry.target);
          io.unobserve(entry.target);
        }
      });
    }, options || { threshold: 0.2 });
    elements.forEach(function (el) { io.observe(el); });
    observers.push(io);
  }

  function init() {
    teardown();
    var root = document.querySelector(".md-content");
    if (!root || reduceMotion) return;

    document.documentElement.classList.add("jolt-js");

    var reveal = Array.prototype.slice.call(
      root.querySelectorAll(".md-typeset .grid.cards > ul > li, .md-typeset > h2, .md-typeset .tabbed-set, .jh-stat")
    );
    reveal.forEach(function (el, idx) {
      el.classList.add("jolt-reveal");
      el.style.transitionDelay = (idx % 6) * 70 + "ms";
    });
    onView(reveal, function (el) { el.classList.add("is-visible"); }, { threshold: 0.12 });

    var hero = root.querySelector(".jh");
    if (!hero) return;

    var rotator = hero.querySelector(".jh-rotate");
    if (rotator) rotateWords(rotator);

    var code = Array.prototype.slice.call(hero.querySelectorAll(".jh-code[data-type]"));
    if (code.length) typeCode(code);

    onView(Array.prototype.slice.call(document.querySelectorAll(".jh-num[data-count]")), countUp, { threshold: 0.6 });
  }

  if (window.document$ && typeof window.document$.subscribe === "function") {
    window.document$.subscribe(init);
  } else if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", init);
  } else {
    init();
  }
})();
