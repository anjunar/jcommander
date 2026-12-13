// Builds JCommander's application icon in every size the three systems ask for, from one drawing.
// Needs Node and rsvg-convert (MSYS2 "mingw-w64-ucrt-x86_64-librsvg", or librsvg on Linux/macOS).
//   node packaging/icons/build-icons.mjs
// Writes next to this script: jcommander.svg, jcommander-macos.svg, png/jcommander-<n>.png,
// jcommander.ico (Windows) and jcommander.icns (macOS). The results are checked in; run it again after a change.
import { execFileSync } from "node:child_process";
import { mkdirSync, readFileSync, unlinkSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));

/** The drawing: a graphite tile with "JC" in brass, the colours of commander.css. `inset` is the empty margin
 *  around the tile (macOS draws its icons on a smaller body within the canvas), `radius` its corners. */
function svg({ inset, radius }) {
  const size = 1024 - 2 * inset;
  // The letters are laid out for the full 1024 tile and scaled into the body.
  const scale = size / 1024;
  return `<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" viewBox="0 0 1024 1024">
  <defs>
    <linearGradient id="tile" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="#2e323b"/>
      <stop offset="1" stop-color="#15171c"/>
    </linearGradient>
    <linearGradient id="brass" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="#f0d3a5"/>
      <stop offset="1" stop-color="#d4a45c"/>
    </linearGradient>
  </defs>
  <rect x="${inset}" y="${inset}" width="${size}" height="${size}" rx="${radius}" fill="url(#tile)"/>
  <rect x="${inset + 6}" y="${inset + 6}" width="${size - 12}" height="${size - 12}" rx="${radius - 6}" fill="none"
        stroke="#4a4e58" stroke-width="12"/>
  <g transform="translate(${inset} ${inset}) scale(${scale})" fill="none" stroke="url(#brass)" stroke-width="112"
     stroke-linecap="round" stroke-linejoin="round">
    <path d="M 236 286 H 426 M 386 286 V 596 A 124 124 0 0 1 138 596"/>
    <path d="M 880 382 A 196 196 0 1 0 880 642"/>
  </g>
</svg>
`;
}

const flat = svg({ inset: 40, radius: 210 });
const mac = svg({ inset: 100, radius: 185 });
writeFileSync(join(here, "jcommander.svg"), flat);
writeFileSync(join(here, "jcommander-macos.svg"), mac);

mkdirSync(join(here, "png"), { recursive: true });
const tmp = join(here, "png");
function render(source, size, name) {
  const out = join(tmp, name);
  execFileSync("rsvg-convert", ["-w", String(size), "-h", String(size), "-o", out, join(here, source)]);
  return readFileSync(out);
}

// Linux (hicolor) and the window: 16 … 512.
const linuxSizes = [16, 24, 32, 48, 64, 128, 256, 512];
const png = Object.fromEntries(linuxSizes.map(s => [s, render("jcommander.svg", s, `jcommander-${s}.png`)]));

// Windows: an ICO of PNG frames 16, 20, 24, 32, 40, 48, 64, 256 (the sizes Explorer and the taskbar ask for).
const icoSizes = [16, 20, 24, 32, 40, 48, 64, 256];
const icoFrames = icoSizes.map(s => png[s] ?? render("jcommander.svg", s, `jcommander-${s}.png`));
{
  const header = Buffer.alloc(6 + 16 * icoFrames.length);
  header.writeUInt16LE(0, 0); header.writeUInt16LE(1, 2); header.writeUInt16LE(icoFrames.length, 4);
  let offset = header.length;
  icoFrames.forEach((data, i) => {
    const e = 6 + 16 * i, s = icoSizes[i];
    header.writeUInt8(s >= 256 ? 0 : s, e); header.writeUInt8(s >= 256 ? 0 : s, e + 1);
    header.writeUInt8(0, e + 2); header.writeUInt8(0, e + 3);
    header.writeUInt16LE(1, e + 4); header.writeUInt16LE(32, e + 6);
    header.writeUInt32LE(data.length, e + 8); header.writeUInt32LE(offset, e + 12);
    offset += data.length;
  });
  writeFileSync(join(here, "jcommander.ico"), Buffer.concat([header, ...icoFrames]));
}

// macOS: an ICNS with every PNG type from 16 to 1024 (512@2x), drawn on the macOS body.
const icnsTypes = [["icp4", 16], ["ic11", 32], ["icp5", 32], ["ic12", 64], ["ic07", 128], ["ic13", 256],
                   ["ic08", 256], ["ic14", 512], ["ic09", 512], ["ic10", 1024]];
{
  const chunks = icnsTypes.map(([type, size]) => {
    const data = render("jcommander-macos.svg", size, `macos-${size}.png`);
    unlinkSync(join(tmp, `macos-${size}.png`));
    const head = Buffer.alloc(8);
    head.write(type, 0, "ascii"); head.writeUInt32BE(data.length + 8, 4);
    return Buffer.concat([head, data]);
  });
  const body = Buffer.concat(chunks);
  const head = Buffer.alloc(8);
  head.write("icns", 0, "ascii"); head.writeUInt32BE(body.length + 8, 4);
  writeFileSync(join(here, "jcommander.icns"), Buffer.concat([head, body]));
}
console.log("icons written to", here);
