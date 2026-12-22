const reader = document.querySelector("main");
const toggle = document.querySelector("header button");
const search = document.querySelector("input");
const nav = document.querySelector("nav");
const contents = [...document.querySelectorAll("nav a")].map(link => {
  const article = document.getElementById(link.hash.slice(1));
  const lines = [...article.querySelectorAll("h1, h2, h3, p, li, tr, pre")];
  return { link, article, lines };
});

function menu(open) {
  toggle.setAttribute("aria-expanded", String(open));
  document.querySelector("aside").classList.toggle("open", open);
  if (open) search.focus();
}

function filter() {
  const query = search.value.trim().toLowerCase();
  for (const entry of contents) {
    entry.match = query && entry.lines.find(line => line.textContent.toLowerCase().includes(query));
    entry.link.hidden = !!query && !entry.match;
  }
  // Prefer chapters named after the operation over incidental mentions on the home page.
  const rank = entry => entry.match?.tagName === "H1" ? 0 : entry.article.id === "index" ? 2 : 1;
  const ordered = query ? [...contents].sort((a, b) => rank(a) - rank(b)) : contents;
  nav.replaceChildren(...ordered.map(entry => entry.link));
  document.querySelector("[role=status]").hidden = contents.some(({ link }) => !link.hidden);
}

function navigate() {
  const current = contents.find(({ link }) => link.hash === location.hash) || contents[0];
  for (const { link, article } of contents) {
    article.hidden = article !== current.article;
    if (article === current.article) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  }
  document.title = current.article.id === "index" ? "运维中心使用手册" : current.link.textContent + " · 运维中心使用手册";
  menu(false);
  const matched = current.match;
  search.value = "";
  filter();
  current.link.scrollIntoView({ block: "nearest" });
  reader.focus({ preventScroll: true });
  reader.scrollTop = 0;
  reader.querySelector(".match")?.classList.remove("match");
  if (matched && matched.tagName !== "H1") {
    matched.classList.add("match");
    matched.scrollIntoView({ block: "center" });
  }
}

toggle.addEventListener("click", () => menu(toggle.getAttribute("aria-expanded") !== "true"));
document.addEventListener("keydown", event => {
  if (event.key === "Escape" && toggle.getAttribute("aria-expanded") === "true") {
    menu(false);
    toggle.focus();
  }
});
search.addEventListener("input", filter);
search.addEventListener("keydown", event => {
  if (event.key === "Enter" && !event.isComposing) nav.querySelector("a:not([hidden])")?.click();
});
document.addEventListener("click", event => {
  const link = event.target.closest("a");
  if (link?.hash && link.hash === location.hash) {
    event.preventDefault();
    navigate();
  }
});
for (const image of reader.querySelectorAll("img")) {
  const link = document.createElement("a");
  link.href = image.src;
  link.target = "_blank";
  link.rel = "noopener";
  link.title = "查看原图";
  image.replaceWith(link);
  link.append(image);
}
window.addEventListener("hashchange", navigate);
navigate();
