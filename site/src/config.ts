// Single source of truth for outward links and brand strings.
// Swap the placeholder URLs below for the real ones — they're referenced
// everywhere (nav, hero, CTA, footer) so one edit here propagates.
export const site = {
  brand: 'CAMSHAFT',
  version: 'v0.1.0-SNAPSHOT',
  coordinates: 'dev.sarathkumarks:camshaft-engine',
  links: {
    github: 'https://github.com/sarathkumar365/camshaft-engine',
    docs: 'https://github.com/sarathkumar365/camshaft-engine/tree/main/Docs',
  },
} as const;
