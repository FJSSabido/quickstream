// Comprueba que el código de las páginas web (public/*.html) se puede ejecutar: un
// error de sintaxis (por ejemplo, declarar dos veces la misma variable) deja la
// página parada en «Conectando…» sin avisar. Uso: npm test
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const dir = path.join(__dirname, 'public');
let failed = 0;
for (const file of fs.readdirSync(dir).filter((f) => f.endsWith('.html'))) {
  const html = fs.readFileSync(path.join(dir, file), 'utf8');
  const scripts = [...html.matchAll(/<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/g)].map((m) => m[1]);
  scripts.forEach((code, i) => {
    try {
      new vm.Script(code, { filename: `${file} (script ${i + 1})` });
    } catch (e) {
      failed++;
      console.error(`✗ ${file} (script ${i + 1}): ${e.message}`);
    }
  });
  if (scripts.length) console.log(`✓ ${file}`);
}
process.exit(failed ? 1 : 0);
