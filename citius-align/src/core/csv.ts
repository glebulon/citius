/**
 * Minimal RFC 4180 style CSV reader.
 *
 * Written here instead of pulled from npm because the ingest path is the one
 * place a dependency bump could silently change what a session means.
 */

export interface CsvTable {
  header: string[];
  rows: string[][];
  /** Rows whose field count differs from the header. */
  raggedRows: number;
}

export function parseCsv(text: string): CsvTable {
  const records = splitRecords(stripBom(text));
  if (records.length === 0) return { header: [], rows: [], raggedRows: 0 };
  const [header, ...rows] = records;
  let raggedRows = 0;
  for (const row of rows) {
    if (row.length !== header.length) raggedRows += 1;
  }
  return { header, rows, raggedRows };
}

export interface CsvObjects {
  header: string[];
  records: Array<Record<string, string>>;
  raggedRows: number;
}

export function parseCsvObjects(text: string): CsvObjects {
  const table = parseCsv(text);
  const records = table.rows.map((row) => {
    const obj: Record<string, string> = {};
    for (let i = 0; i < table.header.length; i += 1) {
      obj[table.header[i]] = row[i] ?? '';
    }
    return obj;
  });
  return { header: table.header, records, raggedRows: table.raggedRows };
}

function stripBom(text: string): string {
  return text.charCodeAt(0) === 0xfeff ? text.slice(1) : text;
}

function splitRecords(text: string): string[][] {
  const records: string[][] = [];
  let field = '';
  let record: string[] = [];
  let inQuotes = false;
  let sawAny = false;

  const endField = () => {
    record.push(field);
    field = '';
  };
  const endRecord = () => {
    endField();
    // Ignore blank lines that carry no content at all.
    if (record.length === 1 && record[0] === '') {
      record = [];
      return;
    }
    records.push(record);
    record = [];
  };

  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    sawAny = true;
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          field += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        field += ch;
      }
      continue;
    }
    if (ch === '"') {
      inQuotes = true;
    } else if (ch === ',') {
      endField();
    } else if (ch === '\n') {
      endRecord();
    } else if (ch === '\r') {
      if (text[i + 1] === '\n') i += 1;
      endRecord();
    } else {
      field += ch;
    }
  }
  if (sawAny && (field !== '' || record.length > 0)) endRecord();
  return records;
}

/** Quote one cell when it contains a comma, quote, or line break. */
export function csvField(value: string): string {
  return /[",\n\r]/.test(value) ? `"${value.replace(/"/g, '""')}"` : value;
}

/** Serialise one record; null/undefined cells become empty. */
export function csvRow(values: ReadonlyArray<string | number | null | undefined>): string {
  return values.map((v) => csvField(v == null ? '' : String(v))).join(',');
}

/** Numeric field parsing that treats blank and unparseable cells as absent. */
export function numeric(value: string | undefined): number | null {
  if (value == null) return null;
  const trimmed = value.trim();
  if (trimmed === '') return null;
  const n = Number(trimmed);
  return Number.isFinite(n) ? n : null;
}
