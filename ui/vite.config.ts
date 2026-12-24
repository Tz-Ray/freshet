import { defineConfig } from 'vite';

const api = process.env.FRESHET_API ?? 'http://localhost:8080';

export default defineConfig(({ mode }) => ({
    base: './',
    server: { port: 5173, proxy: { '/api': api } },
    build: { target: 'es2023', modulePreload: false, outDir: mode === 'demo' ? 'dist-demo' : 'dist' },
    worker: { format: 'es' },
}));
