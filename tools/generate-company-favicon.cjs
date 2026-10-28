// Embed the unchanged official PNG in a square SVG viewport showing only its brand symbol.
const fs = require('node:fs');
const path = require('node:path');
const assets = path.resolve(__dirname, '../frontend/src/assets/login');
const png = fs.readFileSync(path.join(assets, 'company-logo.png'));
const width = png.readUInt32BE(16), height = png.readUInt32BE(20);
if (width !== 468 || height !== 129) throw new Error('Review the symbol viewport before using a different logo');
const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="-6 -2 132 132"><image width="${width}" height="${height}" href="data:image/png;base64,${png.toString('base64')}"/></svg>\n`;
fs.writeFileSync(path.join(assets, 'company-favicon.svg'), svg);
