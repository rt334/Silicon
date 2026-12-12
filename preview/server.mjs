import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT_DIR = path.resolve(__dirname, '..');
const PREVIEW_DIR = path.resolve(__dirname);
const SPRITES_DIR = path.resolve(ROOT_DIR, 'assets', 'sprites');

const PORT = Number(process.env.APP_PORT || 3000);

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
};

function safeResolve(baseDir, relPath) {
  const cleaned = path.normalize(relPath).replace(/^(\.\.(\/|\\|$))+/, '');
  const full = path.resolve(baseDir, cleaned);
  if (!full.startsWith(baseDir + path.sep) && full !== baseDir) return null;
  return full;
}

function sendFile(res, filePath, downloadName = null) {
  fs.readFile(filePath, (err, data) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Not Found');
      return;
    }
    const ext = path.extname(filePath).toLowerCase();
    const headers = {
      'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
      'Cache-Control': 'no-cache',
    };
    if (downloadName) {
      headers['Content-Disposition'] = `attachment; filename="${downloadName}"`;
    }
    res.writeHead(200, headers);
    res.end(data);
  });
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url || '/', `http://localhost:${PORT}`);
  const pathname = decodeURIComponent(url.pathname);

  if (pathname === '/' || pathname === '/index.html') {
    return sendFile(res, path.join(PREVIEW_DIR, 'index.html'));
  }

  if (pathname.startsWith('/sprites/')) {
    const rel = pathname.slice('/sprites/'.length);
    const target = safeResolve(SPRITES_DIR, rel);
    if (!target) {
      res.writeHead(403);
      res.end('Forbidden');
      return;
    }
    const dl = url.searchParams.get('download') === '1' ? path.basename(target) : null;
    return sendFile(res, target, dl);
  }

  const target = safeResolve(PREVIEW_DIR, pathname.replace(/^\/+/, ''));
  if (!target) {
    res.writeHead(403);
    res.end('Forbidden');
    return;
  }
  return sendFile(res, target);
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`Silicon Satellite Preview Server running on http://0.0.0.0:${PORT}`);
});
