// Copy + small geometry for the repeating sections. Text strings carry inline
// <b>/<code> markup and are rendered with set:html in the components.

export type FiringRow = {
  deg: string;
  name: string;
  desc: string;
  sig: string;        // path `d` for the 130×34 signature lobe
  sigStroke: string;  // lanes 1–3 lime, 4–5 grey
};

export const firingRows: FiringRow[] = [
  {
    deg: '000°',
    name: 'Plan',
    desc: 'Freeze a graph snapshot, write <b>one step row per node</b>, mark the entry step <code>due</code>. The run carries its own copy of the graph forever after.',
    sig: 'M2 26h54c8 0 10-18 22-18s14 18 22 18h28',
    sigStroke: '#c8ff2e',
  },
  {
    deg: '072°',
    name: 'Claim',
    desc: '<code>FOR UPDATE … SKIP LOCKED</code> lets any number of workers drain the queue with <b>no collisions</b>. Postgres is the lock manager.',
    sig: 'M2 26h30c8 0 10-18 22-18s14 18 22 18h32',
    sigStroke: '#c8ff2e',
  },
  {
    deg: '144°',
    name: 'Execute',
    desc: "Build the run context, resolve <code>{{ }}</code> templates against it, run the step's code, and <b>persist its outputs</b> for the steps downstream.",
    sig: 'M2 26h54c8 0 10-18 22-18s14 18 22 18h28',
    sigStroke: '#c8ff2e',
  },
  {
    deg: '216°',
    name: 'Transition',
    desc: 'Decrement the <b>dependency counts</b> of successor nodes to open what runs next — joins wait for all predecessors — or follow a terminal marker and finalize.',
    sig: 'M2 26h74c8 0 10-18 22-18s14 18 22 18h8',
    sigStroke: '#838d88',
  },
  {
    deg: '288°',
    name: 'Recover',
    desc: 'Retry transient failures with <b>bounded backoff</b>; resurrect steps orphaned by a crashed worker. A poison step cannot loop forever.',
    sig: 'M2 26h94c8 0 10-18 22-18s14 18 8 18',
    sigStroke: '#838d88',
  },
];

export type Guarantee = { no: string; eyebrow: string; h3: string; p: string };

export const guarantees: Guarantee[] = [
  {
    no: 'A',
    eyebrow: 'Durable runs',
    h3: 'Survives the crash',
    p: 'One row per execution. A worker can die mid-step; <b>stale recovery</b> resurrects the orphaned row, retries, and converges. The run is never lost.',
  },
  {
    no: 'B',
    eyebrow: 'Idempotency',
    h3: 'The same event, once',
    p: 'A unique key over <b>workflow · source · subject · event</b> dedupes triggers. Deliver an event twice; the database guarantees exactly one run.',
  },
  {
    no: 'C',
    eyebrow: 'Supersession',
    h3: 'Converge on the newest',
    p: 'A newer run for the same subject <b>supersedes</b> the older in-flight one when their change-sets overlap. No racing duplicates, no stale outcome.',
  },
  {
    no: 'D',
    eyebrow: 'Versioned graphs',
    h3: 'Edit without disturbing flight',
    p: 'JSONB definitions on a draft / active / archived lifecycle. Each run executes its <b>frozen snapshot</b> — editing never touches runs already moving.',
  },
];

export type Spi = { name: string; desc: string };

export const spis: Spi[] = [
  { name: 'WorkflowStepType', desc: 'a step to execute' },
  { name: 'RunContextContributor', desc: 'named context slots' },
  { name: 'GraphValidationRule', desc: 'authoring checks' },
  { name: 'TriggerValidator', desc: 'validate triggers' },
  { name: 'WorkflowHttpClient', desc: 'outbound HTTP' },
];
