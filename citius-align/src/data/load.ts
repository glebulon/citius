/**
 * Session loading shared by the CLI and the UI server.
 *
 * Accepts a unified session CSV, an `.insgps` track file, or a session folder
 * (folder name `.csv` first, then any CSV inside it).
 */

import { readFile, readdir, stat } from 'node:fs/promises';
import { basename, extname, join, resolve } from 'node:path';
import { decodeInsGps, insGpsToChannels } from './insgps.ts';
import { readSessionCsv, Session, type IngestReport, type SessionOptions } from './session.ts';

export async function loadSession(path: string, options: SessionOptions = {}): Promise<Session> {
  const target = resolve(path);
  const info = await stat(target);
  if (info.isDirectory()) {
    const entries = await readdir(target);
    const preferred = entries.find((e) => e === `${basename(target)}.csv`);
    const candidate = preferred ?? entries.find((e) => extname(e).toLowerCase() === '.csv');
    if (!candidate) throw new Error(`no session CSV in ${target}`);
    return loadSession(join(target, candidate));
  }
  const extension = extname(target).toLowerCase();
  if (extension === '.insgps') {
    const buffer = await readFile(target);
    const decoded = decodeInsGps(buffer);
    const channels = insGpsToChannels(decoded);
    const series = channels.channels;
    const report: IngestReport = {
      format: 'insgps',
      rows: decoded.records.length,
      accepted: series[0]?.length ?? 0,
      rejected: decoded.rejected,
      warnings: channels.warnings,
      channels: series.map((c) => {
        const span = c.lastTime - c.firstTime;
        return {
          id: c.id,
          unit: c.unit,
          samples: c.length,
          rateHz: span > 0 ? (c.length - 1) / span : Number.NaN,
          gaps: c.gaps(c.maxGapSeconds),
        };
      }),
    };
    return new Session({
      channels: series,
      startUtcMs: channels.startUtcMs,
      spanSeconds: channels.spanSeconds,
      report,
    });
  }
  const text = await readFile(target, 'utf8');
  return readSessionCsv(text, options);
}
