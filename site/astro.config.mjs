// @ts-check
import { defineConfig } from 'astro/config';

// Static marketing site for Camshaft Engine. One page, no SSR, no integrations.
// Served at the root of a custom subdomain (GitHub Pages), so no `base` is needed.
export default defineConfig({
  site: 'https://camshaft.sarathkumarks.dev',
});
