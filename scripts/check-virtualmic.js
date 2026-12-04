// Verificação real do microfone virtual (sem mock): cria a fonte Phone-Webcam-Mic,
// grava com parec um tom de 440 Hz, confere que o áudio chegou com pico acima de 8000
// e que a fonte saiu no stop().
// Uso: node scripts/check-virtualmic.js  (só Linux; precisa de pactl e parec)
const assert = require('assert');
const cp = require('child_process');
const mic = require('../src/virtualmic');

const AMOSTRAS = 960; // 20 ms de s16le mono 48 kHz
const PACOTE = AMOSTRAS * 2;
const TIMEOUT_MS = 15000;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function fonteExiste() {
  return cp.execFileSync('pactl', ['list', 'short', 'sources']).toString().includes(mic.SOURCE_NAME);
}

function pico(buf) {
  let max = 0;
  for (let i = 0; i + 1 < buf.length; i += 2) max = Math.max(max, Math.abs(buf.readInt16LE(i)));
  return max;
}

function modulosDaFonte() {
  return cp.execFileSync('pactl', ['list', 'short', 'modules']).toString().split('\n')
    .filter((l) => l.includes(`source_name=${mic.SOURCE_NAME}`));
}

(async () => {
  assert.strictEqual(process.platform, 'linux', 'esta verificação só roda em Linux');
  // Simula o módulo que sobra quando o app cai sem descarregar: start() tem de removê-lo.
  const velho = cp.execFileSync('pactl', ['load-module', 'module-pipe-source', `source_name=${mic.SOURCE_NAME}`,
    `file=${process.env.XDG_RUNTIME_DIR || '/tmp'}/phone-webcam-mic-velho`, 'format=s16le', 'rate=48000', 'channels=1']).toString().trim();
  const r = mic.start();
  if (!r.success) cp.execFileSync('pactl', ['unload-module', velho]);
  assert.ok(r.success, r.message);
  assert.strictEqual(modulosDaFonte().length, 1, 'o módulo velho não saiu: a fonte ficou duplicada');

  let gravador = null;
  const chegou = [];
  let recebidos = 0;
  let escritas = 0;
  let erroParec = '';
  try {
    assert.ok(fonteExiste(), 'a fonte phone_webcam_mic não apareceu em pactl list short sources');
    gravador = cp.spawn('parec', ['-d', mic.SOURCE_NAME, '--format=s16le', '--rate=48000', '--channels=1', '--raw']);
    gravador.on('error', (e) => { erroParec += e.message; });
    gravador.stderr.on('data', (b) => { erroParec += b.toString(); });
    gravador.stdout.on('data', (b) => { chegou.push(b); recebidos += b.length; });

    const inicio = Date.now();
    let n = 0;
    while (recebidos < 10 * PACOTE && Date.now() - inicio < TIMEOUT_MS) {
      const pacote = Buffer.alloc(PACOTE);
      for (let i = 0; i < AMOSTRAS; i++) {
        pacote.writeInt16LE(Math.round(12000 * Math.sin((2 * Math.PI * 440 * (n + i)) / mic.RATE)), 2 * i);
      }
      n += AMOSTRAS;
      if (mic.write(pacote)) escritas++;
      await sleep(20);
    }
    assert.ok(
      recebidos >= 4 * PACOTE,
      `parec recebeu ${recebidos} byte(s) em ${TIMEOUT_MS} ms (escritas aceitas: ${escritas}). ${erroParec}`
    );
  } finally {
    if (gravador) gravador.kill();
    mic.stop();
  }
  const maxPico = pico(Buffer.concat(chegou));
  assert.ok(maxPico > 8000, `pico do áudio gravado foi ${maxPico}; esperava acima de 8000`);
  assert.ok(!fonteExiste(), 'a fonte phone_webcam_mic continuou em pactl depois do stop()');
  console.log(`OK: parec recebeu ${recebidos} byte(s) (${escritas} pacotes aceitos), pico ${maxPico}; fonte saiu no stop()`);
})().catch((e) => {
  console.error(`falhou: ${e.message}`);
  process.exit(1);
});
