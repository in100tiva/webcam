/**
 * Microfone virtual: o áudio do celular vira a fonte "Phone-Webcam-Mic" no PC.
 * Escrevemos PCM s16le mono 48 kHz num FIFO que o module-pipe-source do PipeWire/PulseAudio lê.
 */
// simplificação: só Linux (PipeWire/PulseAudio via pactl); Windows/macOS precisam de driver de áudio virtual, trocar quando houver pedido.
// simplificação: sem correção de deriva entre o relógio do celular e o do PC (o module-pipe-source descarta o excesso; medido ~200 ms); se o atraso crescer em chamada longa, trocar por pw-cat com taxa adaptativa.

const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const SOURCE_NAME = 'phone_webcam_mic';
const RATE = 48000;
// Só no diretório privado da sessão (0700): em /tmp, outro usuário poderia trocar o FIFO por um link.
const FIFO = process.env.XDG_RUNTIME_DIR ? path.join(process.env.XDG_RUNTIME_DIR, 'phone-webcam-mic') : null;

let fd = null;
let moduleId = null;

function stop() {
  if (fd !== null) {
    try {
      fs.closeSync(fd);
    } catch (e) {
      // já estava fechado
    }
    fd = null;
  }
  if (moduleId !== null) {
    try {
      execFileSync('pactl', ['unload-module', moduleId]);
    } catch (e) {
      // o módulo já saiu (PipeWire/PulseAudio reiniciou)
    }
    moduleId = null;
  }
}

function start() {
  stop();
  if (process.platform !== 'linux') {
    console.warn('[mic] microfone do celular: só Linux nesta versão');
    return { success: false, message: 'Microfone do celular: só Linux nesta versão' };
  }
  if (!FIFO) {
    console.error('[mic] XDG_RUNTIME_DIR ausente: sem lugar seguro para o FIFO do microfone');
    return { success: false, message: 'XDG_RUNTIME_DIR ausente' };
  }
  try {
    // Remove o módulo de uma execução que caiu sem descarregar; senão a fonte duplica.
    const linhas = execFileSync('pactl', ['list', 'short', 'modules']).toString().split('\n');
    for (const linha of linhas) {
      const cols = linha.split('\t');
      if (cols[1] === 'module-pipe-source' && cols[2] && cols[2].includes(`source_name=${SOURCE_NAME}`)) {
        execFileSync('pactl', ['unload-module', cols[0]]);
      }
    }
    moduleId = execFileSync('pactl', [
      'load-module', 'module-pipe-source',
      `source_name=${SOURCE_NAME}`,
      `file=${FIFO}`,
      'format=s16le',
      `rate=${RATE}`,
      'channels=1',
      'source_properties=device.description=Phone-Webcam-Mic'
    ]).toString().trim();
    // O_NONBLOCK: sem ninguém gravando a fonte, o escritor não pode travar o áudio do celular.
    fd = fs.openSync(FIFO, fs.constants.O_WRONLY | fs.constants.O_NONBLOCK);
    console.log('[mic] microfone virtual criado: Phone-Webcam-Mic');
    return { success: true };
  } catch (e) {
    console.error('[mic] não consegui criar o microfone virtual (pactl):', e.message);
    stop();
    return { success: false, message: e.message };
  }
}

// Pacote de 20 ms (1920 bytes) cabe no PIPE_BUF: a escrita é atômica ou dá EAGAIN.
function write(pcm) {
  if (fd === null) return false;
  try {
    fs.writeSync(fd, pcm);
    return true;
  } catch (e) {
    // EAGAIN é o normal com ninguém gravando: o buffer do pipe encheu, descarta sem log.
    if (e.code === 'EAGAIN') return false;
    console.error('[mic] erro ao escrever no microfone virtual:', e.message);
    try {
      fs.closeSync(fd);
    } catch (_) {
      // já fechado
    }
    fd = null;
    return false;
  }
}

module.exports = { start, write, stop, SOURCE_NAME, RATE };
