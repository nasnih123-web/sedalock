/**
 * Static Glisse event-rule tests (acceptance §7.2-a).
 *
 * Glisse components never take `onChange`. The only handlers are
 * `onValueChange` (value controls), `onCheckedChange` (Switch/Checkbox)
 * and `onOpenChange` (Sheet/Dialog/Modal). This test scans every source
 * file so a future `onChange` on any Glisse component fails the suite.
 */
import { describe, expect, it } from 'vitest';
import * as fs from 'node:fs';
import * as path from 'node:path';

const SRC_DIR = path.resolve(process.cwd(), 'src');

// A bare `onChange` prop: word-boundary "onChange" followed by `=`.
// "onValueChange", "onCheckedChange" and "onOpenChange" do NOT contain
// the substring "onChange", so this regex cannot match them.
const BARE_ON_CHANGE = /\bonChange\s*=/;

function collectSourceFiles(dir: string): string[] {
  const out: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      out.push(...collectSourceFiles(full));
    } else if (/\.(ts|tsx)$/.test(entry.name)) {
      out.push(full);
    }
  }
  return out;
}

describe('Glisse event rules (static)', () => {
  it('no source file uses onChange on any component', () => {
    const files = collectSourceFiles(SRC_DIR);
    expect(files.length).toBeGreaterThan(0);
    const offenders: string[] = [];
    for (const file of files) {
      const lines = fs.readFileSync(file, 'utf8').split('\n');
      lines.forEach((line, index) => {
        if (BARE_ON_CHANGE.test(line)) {
          offenders.push(
            `${path.relative(process.cwd(), file)}:${index + 1}: ${line.trim()}`,
          );
        }
      });
    }
    expect(offenders).toEqual([]);
  });

  it('uses the Glisse handlers instead (the scan is not vacuous)', () => {
    const files = collectSourceFiles(SRC_DIR);
    const all = files.map((file) => fs.readFileSync(file, 'utf8')).join('\n');
    expect(all).toMatch(/onValueChange/);
    expect(all).toMatch(/onCheckedChange/);
    expect(all).toMatch(/onOpenChange/);
  });
});
