// A QR code drawn here, in the page: the text never leaves it.
import qrcode from 'qrcode-generator';

/** The dark squares as one SVG path, and the width in squares with the quiet zone. */
export function qrPath(text: string): { d: string; size: number } {
  const q = qrcode(0, 'M');
  q.addData(text); q.make();
  const n = q.getModuleCount();
  let d = '';
  for (let y = 0; y < n; y++) for (let x = 0; x < n; x++) if (q.isDark(y, x)) d += `M${x + 4} ${y + 4}h1v1h-1z`;
  return { d, size: n + 8 };
}
export function Qr({ text, label }: { text: string; label: string }) {
  const { d, size } = qrPath(text);
  return <svg role="img" aria-label={label} viewBox={`0 0 ${size} ${size}`} shapeRendering="crispEdges" className="w-48 h-48 bg-white rounded border border-light-outline-variant"><path d={d} fill="#000" /></svg>;
}
