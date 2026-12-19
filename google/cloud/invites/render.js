import { fileURLToPath } from "node:url";
import { createCanvas, GlobalFonts, loadImage } from "@napi-rs/canvas";
import { draw } from "./art/card.js";

const asset = name => fileURLToPath(new URL("art/" + name, import.meta.url));
for (const face of ["Barlow", "Pen", "Body", "Bold", "Newsreader"]) {
  if (!GlobalFonts.registerFromPath(asset(face + ".woff2"), face)) throw new Error("Missing font " + face);
}
const emoji = import.meta.resolve("@fontsource/noto-color-emoji/files/noto-color-emoji-emoji-400-normal.woff2");
if (!GlobalFonts.registerFromPath(fileURLToPath(emoji), "InviteEmoji")) throw new Error("Missing emoji font");

// Only read bundled images. Reuse decoded artwork, but give each request its own drawing surfaces.
const artwork = Promise.all(["background.png", "paper.jpg", "flashpaper.png"].map(name => loadImage(asset(name))));

export async function render(group, admin) {
  const [background, paper, icon] = await artwork;
  const surface = () => createCanvas(1200, 630);
  const card = surface();
  draw(card, group, admin, { background, paper, icon, surface });
  return card.encode("jpeg", 90);
}
