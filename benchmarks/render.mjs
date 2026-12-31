// Run with Node from any directory. The checked-in SVG needs no renderer on GitHub.
import { readFileSync, writeFileSync } from 'node:fs';
import assert from 'node:assert/strict';

const file = name => new URL(name, import.meta.url);
const modes = ['PESSIMISTIC', 'OPTIMISTIC'];
const runs = [1, 2].map(run => {
  const [header, ...lines] = readFileSync(file('run-' + run + '.csv'), 'utf8').trim().split(/\r?\n/);
  const fields = header.split(',');
  const waves = lines.map(line => Object.fromEntries(line.split(',').map((v, i) =>
    [fields[i], fields[i] === 'mode' ? v : Number(v)])));
  assert.equal(waves.length, 48);
  return [1, 10, 100].map(seats => modes.map(mode => {
    const group = waves.filter(w => w.seats === seats && w.mode === mode).sort((a, b) => a.round - b.round);
    assert.equal(group.length, 8);
    group.forEach((w, i) => {
      assert.equal(w.round, i + 1);
      assert.equal(w.http_201, seats);
      assert.equal(w.active_claims, seats);
      assert.equal(w.http_409, 100 - seats);
      assert.ok(w.wave_ms > 0);
    });
    return group;
  }));
});

const total = (rows, key) => rows.reduce((sum, w) => sum + w[key], 0);
const rate = group => 1000 * total(group, 'http_201') / total(group, 'wave_ms');
const all = runs.flat(3);
console.log('Measured holds', total(all, 'http_201'), 'conflicts', total(all, 'http_409'));
for (const [i, seats] of [1, 10, 100].entries()) {
  const wins = runs.reduce((sum, run) => sum + run[i][1].filter((w, j) =>
    w.wave_ms < run[i][0][j].wave_ms).length, 0);
  console.log(seats, 'seats, faster optimistic waves', wins, 'of 16');
}

const colors = ['#415fca', '#007c68'];
const svg = [`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1040 430" role="img" aria-labelledby="title desc">
<title id="title">Booking results for two local runs with 100 clients</title>
<desc id="desc">Left, milliseconds until the last reply when everyone requests one seat. Right, committed holds per second when each customer requests a different seat. Each run contains eight measured rounds per strategy.</desc>
<style>
text { font: 17px -apple-system,BlinkMacSystemFont,"Segoe UI",Arial,sans-serif; fill:#41526b }
.head { font-size:23px; font-weight:700; fill:#12233e }
.label { font-weight:650; fill:#172d4b }
.grid { stroke:#d6e0ec; stroke-width:1.2 }
</style>
<rect width="1040" height="430" rx="18" fill="#f5f8fc"/>
<path class="grid" d="M0 62H1040M540 84V402"/>
<rect x="30" y="23" width="15" height="15" rx="2" fill="${colors[0]}"/>
<text class="label" x="55" y="37">Pessimistic</text>
<circle cx="206" cy="31" r="8" fill="${colors[1]}"/>
<text class="label" x="222" y="37">Optimistic</text>
<text x="1007" y="37" text-anchor="end">100 clients per round</text>
<text class="head" x="30" y="104">One contested seat</text>
<text x="30" y="133">Time to last reply (ms) · lower is faster</text>
<text class="head" x="573" y="104">100 different seats</text>
<text x="573" y="133">Successful holds / second · higher is faster</text>`];

// Keep the two JVM runs separate. Don't draw a trend across the restart.
const timeY = ms => Math.round(355 - (ms - 500) * 0.235);
for (let ms = 500; ms <= 1300; ms += 200) {
  const y = timeY(ms);
  svg.push(`<text x="76" y="${y + 6}" text-anchor="end">${ms}</text><path class="grid" d="M88 ${y}H509"/>`);
}
svg.push('<path d="M299 164V356" stroke="#91a5bd" stroke-dasharray="4 5"/>');
runs.forEach((run, i) => {
  const start = 100 + 217 * i;
  svg.push(`<text class="label" x="${start + 91}" y="394" text-anchor="middle">Run ${i + 1}</text>`);
  run[0].forEach((group, mode) => {
    const points = group.map((w, j) => {
      assert.ok(w.wave_ms >= 500 && w.wave_ms <= 1300, 'Update the time axis');
      return [start + 26 * j, timeY(w.wave_ms)];
    });
    svg.push(`<polyline points="${points.map(p => p.join(',')).join(' ')}" stroke="${colors[mode]}" stroke-width="2.8" fill="none"/>`);
    for (const [x, y] of points) {
      svg.push(mode ? `<circle cx="${x}" cy="${y}" r="5.5" fill="${colors[mode]}"/>`
                    : `<rect x="${x - 5}" y="${y - 5}" width="10" height="10" fill="${colors[mode]}"/>`);
    }
  });
});

for (let n = 0; n <= 250; n += 50) {
  const x = 646 + 1.38 * n;
  svg.push(`<path class="grid" d="M${x} 164V356"/><text x="${x}" y="394" text-anchor="middle">${n}</text>`);
}
runs.forEach((run, i) => {
  const top = 173 + 102 * i;
  svg.push(`<text class="label" x="573" y="${top + 43}">Run ${i + 1}</text>`);
  run[2].forEach((group, mode) => {
    const r = rate(group);
    assert.ok(r > 60 && r <= 250, 'Update the throughput axis');
    const width = Math.round(1.38 * r);
    const y = top + 39 * mode;
    svg.push(`<rect x="646" y="${y}" width="${width}" height="33" rx="4" fill="${colors[mode]}"/>
<text x="${636 + width}" y="${y + 23}" text-anchor="end" style="fill:white;font-weight:700">${r.toFixed(1)}</text>`);
  });
});
writeFileSync(file('results.svg'), svg.join('\n') + '\n</svg>\n');
