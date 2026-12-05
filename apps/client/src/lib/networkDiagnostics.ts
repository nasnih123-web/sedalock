/**
 * SedaLock — network diagnostics for the model download screen (issue 2).
 *
 * Three checks, all done from the app (WebView fetch on device, plain
 * fetch in the browser):
 *   1. IP location — ip-api.com first, ipapi.co as fallback (both free,
 *      no key). Shows the user where the download servers see them.
 *   2. Reachability of https://huggingface.co/ (hosts 5 of the 6 model
 *      files) and https://github.com/ (hosts Silero VAD). `mode:
 *      'no-cors'` is deliberate: neither host sends CORS headers, but
 *      an opaque response still proves the server is reachable.
 *   3. Advice on the VPN / filter-breaker: ON when a download host is
 *      unreachable, OFF (optional, for speed) when everything is
 *      reachable and the IP already looks non-Iranian.
 *
 * Nothing here is a guess about the user's network: every sentence the
 * screen shows comes from one of the three checks above.
 */

export type DiagnosticsAdviceKey = 'all-ok' | 'vpn-on' | 'offline' | 'unknown';

export interface NetworkDiagnostics {
  ipCountry: string | null;
  ipCountryCode: string | null;
  ipAddress: string | null;
  huggingfaceReachable: boolean;
  githubReachable: boolean;
  adviceFa: string;
  adviceKey: DiagnosticsAdviceKey;
}

type FetchFn = (input: string, init?: RequestInit) => Promise<Response>;

const IP_API_URL = 'https://ip-api.com/json/?fields=status,country,countryCode,query';
const IPAPI_CO_URL = 'https://ipapi.co/json/';
const HUGGINGFACE_URL = 'https://huggingface.co/';
const GITHUB_URL = 'https://github.com/';

async function fetchWithTimeout(
  fetchImpl: FetchFn,
  url: string,
  timeoutMs: number,
  init?: RequestInit,
): Promise<Response> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    return await fetchImpl(url, { ...init, signal: controller.signal });
  } finally {
    clearTimeout(timer);
  }
}

async function probeHost(fetchImpl: FetchFn, url: string): Promise<boolean> {
  try {
    await fetchWithTimeout(fetchImpl, url, 10_000, { mode: 'no-cors' });
    return true;
  } catch {
    return false;
  }
}

async function lookupIp(fetchImpl: FetchFn): Promise<{
  country: string | null;
  countryCode: string | null;
  ip: string | null;
}> {
  try {
    const res = await fetchWithTimeout(fetchImpl, IP_API_URL, 8_000);
    const data = (await res.json()) as {
      status?: string;
      country?: string;
      countryCode?: string;
      query?: string;
    };
    if (data.status === 'success') {
      return {
        country: data.country ?? null,
        countryCode: data.countryCode ?? null,
        ip: data.query ?? null,
      };
    }
  } catch {
    // Fall through to the second provider.
  }
  try {
    const res = await fetchWithTimeout(fetchImpl, IPAPI_CO_URL, 8_000);
    const data = (await res.json()) as {
      country_name?: string;
      country_code?: string;
      ip?: string;
    };
    return {
      country: data.country_name ?? null,
      countryCode: data.country_code ?? null,
      ip: data.ip ?? null,
    };
  } catch {
    return { country: null, countryCode: null, ip: null };
  }
}

function buildAdvice(
  huggingfaceReachable: boolean,
  githubReachable: boolean,
  countryCode: string | null,
): { adviceFa: string; adviceKey: DiagnosticsAdviceKey } {
  if (huggingfaceReachable && githubReachable) {
    const vpnNote =
      countryCode !== null && countryCode !== 'IR'
        ? ' به‌نظر می‌رسد فیلترشکن روشن است؛ برای سرعت بیشتر می‌توانید آن را خاموش کنید.'
        : '';
    return {
      adviceKey: 'all-ok',
      adviceFa: `اتصال به هر دو سرور برقرار است؛ برای دانلود مدل‌ها فیلترشکن لازم نیست.${vpnNote}`,
    };
  }
  if (!huggingfaceReachable && githubReachable) {
    return {
      adviceKey: 'vpn-on',
      adviceFa:
        'سرور huggingface.co در دسترس نیست، ولی github.com در دسترس است. بیشتر مدل‌ها از huggingface.co دانلود می‌شوند؛ فیلترشکن را روشن کنید و دوباره بررسی کنید.',
    };
  }
  if (huggingfaceReachable && !githubReachable) {
    return {
      adviceKey: 'vpn-on',
      adviceFa:
        'سرور github.com در دسترس نیست. فایل تشخیص گفتار (Silero VAD) از آنجا دانلود می‌شود؛ فیلترشکن را روشن کنید و دوباره بررسی کنید.',
    };
  }
  return {
    adviceKey: 'offline',
    adviceFa:
      'هیچ‌کدام از سرورهای دانلود در دسترس نیستند. اتصال اینترنت را بررسی کنید؛ اگر فیلترشکن خاموش است آن را روشن کنید و دوباره بررسی کنید.',
  };
}

export async function runNetworkDiagnostics(
  fetchImpl: FetchFn = fetch,
): Promise<NetworkDiagnostics> {
  const [ip, huggingfaceReachable, githubReachable] = await Promise.all([
    lookupIp(fetchImpl),
    probeHost(fetchImpl, HUGGINGFACE_URL),
    probeHost(fetchImpl, GITHUB_URL),
  ]);
  const { adviceFa, adviceKey } = buildAdvice(
    huggingfaceReachable,
    githubReachable,
    ip.countryCode,
  );
  return {
    ipCountry: ip.country,
    ipCountryCode: ip.countryCode,
    ipAddress: ip.ip,
    huggingfaceReachable,
    githubReachable,
    adviceFa,
    adviceKey,
  };
}
