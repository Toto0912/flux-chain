export function localDateString(value: Date | number): string {
  const d = new Date(value);
  return [String(d.getFullYear()).padStart(4, '0'), String(d.getMonth() + 1).padStart(2, "0"), String(d.getDate()).padStart(2, "0")].join("-");
}

export function localEndOfDay({year, month, day}: {year:number;month:number;day:number}):number {
  const d = new Date(0);
  d.setFullYear(year, month-1, day);
  d.setHours(23,59,59,999);
  return d.getTime();
}

export function normalizeTarget(address: string): string {
  const target = address.trim();
  const colon = target.lastIndexOf(':');
  return target.slice(0, colon + 1) + String(Number(target.slice(colon + 1)));
}

export function validTarget(address: string): boolean {
  const match = /^(\[[0-9a-f:.]+\]|[a-z\d.-]+):(\d{1,5})$/i.exec(address.trim());
  if (!match || Number(match[2]) < 1 || Number(match[2]) > 65535) return false;
  const host = match[1];
  if (host.startsWith("[")) {
    try { return new URL("http://" + host).hostname.startsWith("["); } catch { return false; }
  }
  if (/^[\d.]+$/.test(host)) {
    return host.split(".").length === 4 && host.split(".").every(part => /^(0|[1-9]\d{0,2})$/.test(part) && Number(part) <= 255);
  }
  return host.length <= 253 && host.split(".").every(part => /^[a-z\d]([a-z\d-]{0,61}[a-z\d])?$/i.test(part));
}

export function formatBytes(value: number, rate = false): string {
  const n = Number.isFinite(value) && value > 0 ? value : 0;
  const units = ["B", "KB", "MB", "GB", "TB"];
  const index = n < 1 ? 0 : Math.min(units.length - 1, Math.floor(Math.log(n) / Math.log(1024)));
  return Number((n / 1024 ** index).toFixed(2)) + " " + units[index] + (rate ? "/s" : "");
}
