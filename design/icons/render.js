// Renders the SVG masters to PNG with the Chromium that Playwright provides: node render.js <svg dir> <out dir> <size>...
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');

(async () => {
  const [dir, outDir, ...sizes] = process.argv.slice(2);
  const browser = await chromium.launch();
  fs.mkdirSync(outDir, { recursive: true });
  for (const size of sizes.map(Number)) {
    const page = await browser.newPage({ viewport: { width: size, height: size } });
    for (const f of fs.readdirSync(dir).filter(f => f.endsWith('.svg'))) {
      const svg = fs.readFileSync(path.join(dir, f), 'utf8').replace('<svg ', `<svg width="${size}" height="${size}" `);
      await page.setContent(`<html><body style="margin:0">${svg}</body></html>`);
      await page.screenshot({ path: path.join(outDir, `${f.replace('.svg', '')}-${size}.png`), omitBackground: true });
    }
    await page.close();
  }
  await browser.close();
})();
