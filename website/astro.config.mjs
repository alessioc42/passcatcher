import { defineConfig } from 'astro/config';

export default defineConfig({
  site: 'https://passcatcher.alessioc42.dev',
  vite: { server: { fs: { allow: ['.', '../docs'] } } },
});
