// The entry for a web-standard host: `export default` an object with `fetch`. The index file is part of the
// deployed bundle, so it is parsed and loaded when the host starts the module, not in a request.
//
// No request is sent here to warm the process up: Cloudflare Workers refuses a deployment whose start-up handles
// a request ("Disallowed operation called within global scope", error 10021, tried 2026-12-24). So the first
// request of a process pays for its own first run.

import indexData from '../dist/index.json' with { type: 'json' };

import { createDocsHandler } from './server.js';

export default createDocsHandler(indexData);
