// Writes plain-PNG launcher icons (RGBA solid) for each density bucket — TWO families, told apart by the
// pure-Deno patcher purely by their pixel size (AGP shortens every res path, so names are useless):
//   ic_launcher     48dp  {48,72,96,144,192}   the legacy icon (API 24-25, and any launcher that asks for it)
//   ic_launcher_fg 108dp  {108,162,216,324,432} the adaptive-icon FOREGROUND layer (mipmap-anydpi-v26/
//                                               ic_launcher.xml), over the @color/ic_launcher_bg background
// Both are bitmaps on purpose: a bitmap layer is a ZIP entry the patcher can swap; a vector is not. Run once
// from the template/ dir:  deno run -A generate-icons.ts
const buckets: Record<string, number> = { mdpi: 48, hdpi: 72, xhdpi: 96, xxhdpi: 144, xxxhdpi: 192 };
const FG_DP = 108 / 48;                 // adaptive layers are 108dp; the legacy icon is 48dp
const RGBA = [124, 58, 237, 255]; // placeholder purple (Anubis accent)

const crcTable = (() => {
  const t = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    t[n] = c >>> 0;
  }
  return t;
})();
const crc32 = (b: Uint8Array) => {
  let c = 0xffffffff;
  for (let i = 0; i < b.length; i++) c = crcTable[(c ^ b[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
};
const chunk = (type: string, data: Uint8Array) => {
  const t = new TextEncoder().encode(type);
  const body = new Uint8Array(t.length + data.length);
  body.set(t); body.set(data, t.length);
  const out = new Uint8Array(4 + body.length + 4);
  const dv = new DataView(out.buffer);
  dv.setUint32(0, data.length);
  out.set(body, 4);
  dv.setUint32(4 + body.length, crc32(body));
  return out;
};
const zlib = async (raw: Uint8Array) => {           // PNG IDAT wants zlib-wrapped deflate
  const cs = new CompressionStream("deflate");
  const w = cs.writable.getWriter(); w.write(raw); w.close();
  return new Uint8Array(await new Response(cs.readable).arrayBuffer());
};
const png = async (size: number) => {
  const sig = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
  const ihdr = new Uint8Array(13);
  const dv = new DataView(ihdr.buffer);
  dv.setUint32(0, size); dv.setUint32(4, size);
  ihdr[8] = 8; ihdr[9] = 6;                          // 8-bit depth, colour type 6 = RGBA
  const stride = size * 4 + 1;
  const raw = new Uint8Array(stride * size);
  for (let y = 0; y < size; y++) {
    raw[y * stride] = 0;                             // filter: none
    for (let x = 0; x < size; x++) {
      const o = y * stride + 1 + x * 4;
      raw[o] = RGBA[0]; raw[o + 1] = RGBA[1]; raw[o + 2] = RGBA[2]; raw[o + 3] = RGBA[3];
    }
  }
  const parts = [sig, chunk("IHDR", ihdr), chunk("IDAT", await zlib(raw)), chunk("IEND", new Uint8Array(0))];
  const total = parts.reduce((n, p) => n + p.length, 0);
  const out = new Uint8Array(total); let off = 0;
  for (const p of parts) { out.set(p, off); off += p.length; }
  return out;
};
for (const [b, size] of Object.entries(buckets)) {
  const dir = `app/src/main/res/mipmap-${b}`;
  await Deno.mkdir(dir, { recursive: true });
  await Deno.writeFile(`${dir}/ic_launcher.png`, await png(size));
  console.log(`wrote ${dir}/ic_launcher.png (${size}x${size})`);
  const fg = size * FG_DP;
  await Deno.writeFile(`${dir}/ic_launcher_fg.png`, await png(fg));
  console.log(`wrote ${dir}/ic_launcher_fg.png (${fg}x${fg})`);
}
