import { existsSync, readFileSync, readdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { Marked } from "marked";
import { normalizePath } from "vite";

const docs = fileURLToPath(new URL("../docs/", import.meta.url));
const escape = (value) => value.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll('"', "&quot;");

// The first links in docs/index.md define the reading order in both editions.
function renderManual(html, dev) {
  const files = readdirSync(docs).filter((file) => file.endsWith(".md"));
  const chapters = new Set(["index.md"]);
  const parser = new Marked({
    renderer: {
      html() { throw new Error("Use Markdown instead of raw HTML in the manual"); },
      link({ href, tokens }) {
        if (!/^[a-z-]+\.md$/.test(href) || !files.includes(href)) {
          throw new Error("Invalid offline help link: " + href);
        }
        chapters.add(href);
        return `<a href="#${href.slice(0, -3)}">${this.parser.parseInline(tokens)}</a>`;
      },
      image({ href, text }) {
        if (!/^images\/[a-z0-9-]+\.png$/.test(href) || !existsSync(docs + href)) {
          throw new Error("Invalid manual screenshot: " + href);
        }
        // Reserve the image's layout even when a search jumps past a lazy screenshot.
        const png = readFileSync(docs + href);
        const width = png.readUInt32BE(16), height = png.readUInt32BE(20);
        const src = dev ? "/@fs/" + normalizePath(docs + href) : "../docs/" + href;
        return `<img loading="lazy" width="${width}" height="${height}" alt="${escape(text)}" src="${escape(src)}">`;
      },
    },
  });
  const nav = [], articles = [];
  for (const file of chapters) {
    const id = file.slice(0, -3);
    const source = readFileSync(docs + file, "utf8");
    const title = source.match(/^# (.+)$/m)?.[1];
    if (!title) throw new Error("Missing manual title: " + file);
    nav.push(`<a href="#${id}">${id === "index" ? "手册首页" : escape(title)}</a>`);
    articles.push(`<article id="${id}">${parser.parse(source)}</article>`);
  }
  const missing = files.filter(file => !chapters.has(file));
  if (missing.length) throw new Error("Missing from the manual: " + missing.join(", "));
  return html.replace("<!--chapters-->", () => nav.join("\n"))
    .replace("<!--articles-->", () => articles.join("\n"));
}

// Markdown is compiled only during development/build. The shipped page needs no API.
export function manual() {
  return {
    name: "offline-help",
    transformIndexHtml: {
      order: "pre",
      handler(html, context) {
        if (context.path === "/help.html") return renderManual(html, !!context.server);
      },
    },
  };
}
