import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// The Spring Boot backend. Override with BACKEND_URL=http://host:port npm run dev
const backend = process.env.BACKEND_URL ?? 'http://localhost:8080'

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    // Fail instead of silently moving to another port: the docs say 5173.
    strictPort: true,
    // In dev the browser only ever talks to Vite (localhost:5173). Vite forwards
    // these paths to the backend. Same origin for the browser means no CORS setup
    // is needed during development, and the frontend never hard-codes a backend URL.
    proxy: {
      '/api': backend,
      '/actuator': backend,
    },
  },
})
