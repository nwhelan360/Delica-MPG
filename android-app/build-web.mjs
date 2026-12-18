// Copies the web app (repo root) into www/ for the Android build, plus Capacitor's runtime.
import {mkdirSync, copyFileSync, readFileSync, writeFileSync, rmSync} from 'node:fs';
const root = new URL('../', import.meta.url), www = new URL('www/', import.meta.url);
rmSync(www, {recursive: true, force: true});
mkdirSync(www, {recursive: true});
for (const f of ['manifest.webmanifest', 'icon-192.png', 'icon-512.png', 'apple-touch-icon.png']) copyFileSync(new URL(f, root), new URL(f, www));
copyFileSync(new URL('node_modules/@capacitor/core/dist/capacitor.js', import.meta.url), new URL('capacitor.js', www));
// Load Capacitor's runtime before the app's own script.
const html = readFileSync(new URL('index.html', root), 'utf8').replace('</head>', '<script src="capacitor.js"></script>\n</head>');
writeFileSync(new URL('index.html', www), html);
console.log('www/ ready');
