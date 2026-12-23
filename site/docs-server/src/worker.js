// The entry for a web-standard host: `export default` an object with `fetch`. The index file is part of the
// deployed bundle, so it is parsed and loaded when the host starts the module, not in a request; so is the work
// of the first request. Whether a host allows that much at start-up is for a trial on that host to show.

import indexData from '../dist/index.json' with { type: 'json' };

import { createDocsHandler, warmUp } from './server.js';

const handler = createDocsHandler(indexData);
await warmUp(handler);

export default handler;
