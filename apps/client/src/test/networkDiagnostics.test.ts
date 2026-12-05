/**
 * Network diagnostics (issue 2): the advice the download screen shows
 * must follow the three real checks — IP location, huggingface.co
 * reachability, github.com reachability — never a guess.
 */
import { describe, expect, it, vi } from 'vitest';
import { runNetworkDiagnostics } from '../lib/networkDiagnostics';

type FetchFn = (input: string, init?: RequestInit) => Promise<Response>;

function jsonResponse(data: unknown): Response {
  return { json: async () => data } as Response;
}

function fetchFor(scenario: {
  ipApi?: unknown | Error;
  ipapiCo?: unknown | Error;
  huggingface?: Error | null;
  github?: Error | null;
}): FetchFn {
  return vi.fn(async (url: string) => {
    if (url.startsWith('https://ip-api.com/json')) {
      if (scenario.ipApi instanceof Error) {
        throw scenario.ipApi;
      }
      return jsonResponse(
        scenario.ipApi ?? { status: 'success', country: 'Iran', countryCode: 'IR', query: '1.2.3.4' },
      );
    }
    if (url.startsWith('https://ipapi.co/json')) {
      if (scenario.ipapiCo instanceof Error) {
        throw scenario.ipapiCo;
      }
      return jsonResponse(
        scenario.ipapiCo ?? { country_name: 'Iran', country_code: 'IR', ip: '1.2.3.4' },
      );
    }
    if (url === 'https://huggingface.co/') {
      if (scenario.huggingface instanceof Error) {
        throw scenario.huggingface;
      }
      return {} as Response;
    }
    if (url === 'https://github.com/') {
      if (scenario.github instanceof Error) {
        throw scenario.github;
      }
      return {} as Response;
    }
    throw new Error(`unexpected URL ${url}`);
  }) as FetchFn;
}

describe('runNetworkDiagnostics', () => {
  it('reports all-ok with an Iranian IP when both hosts are reachable', async () => {
    const result = await runNetworkDiagnostics(fetchFor({}));
    expect(result.ipCountry).toBe('Iran');
    expect(result.ipCountryCode).toBe('IR');
    expect(result.ipAddress).toBe('1.2.3.4');
    expect(result.huggingfaceReachable).toBe(true);
    expect(result.githubReachable).toBe(true);
    expect(result.adviceKey).toBe('all-ok');
    expect(result.adviceFa).toContain('فیلترشکن لازم نیست');
    expect(result.adviceFa).not.toContain('خاموش کنید');
  });

  it('advises turning the VPN on when huggingface.co is unreachable', async () => {
    const result = await runNetworkDiagnostics(
      fetchFor({ huggingface: new Error('blocked') }),
    );
    expect(result.huggingfaceReachable).toBe(false);
    expect(result.githubReachable).toBe(true);
    expect(result.adviceKey).toBe('vpn-on');
    expect(result.adviceFa).toContain('huggingface.co');
    expect(result.adviceFa).toContain('فیلترشکن را روشن کنید');
  });

  it('advises turning the VPN on when only github.com is unreachable', async () => {
    const result = await runNetworkDiagnostics(fetchFor({ github: new Error('blocked') }));
    expect(result.huggingfaceReachable).toBe(true);
    expect(result.githubReachable).toBe(false);
    expect(result.adviceKey).toBe('vpn-on');
    expect(result.adviceFa).toContain('github.com');
    expect(result.adviceFa).toContain('Silero VAD');
  });

  it('reports offline when neither host is reachable', async () => {
    const result = await runNetworkDiagnostics(
      fetchFor({ huggingface: new Error('blocked'), github: new Error('blocked') }),
    );
    expect(result.adviceKey).toBe('offline');
    expect(result.adviceFa).toContain('هیچ‌کدام از سرورهای دانلود در دسترس نیستند');
  });

  it('falls back to ipapi.co when ip-api.com fails', async () => {
    const result = await runNetworkDiagnostics(
      fetchFor({
        ipApi: new Error('down'),
        ipapiCo: { country_name: 'Germany', country_code: 'DE', ip: '5.6.7.8' },
      }),
    );
    expect(result.ipCountry).toBe('Germany');
    expect(result.ipCountryCode).toBe('DE');
    expect(result.ipAddress).toBe('5.6.7.8');
    expect(result.adviceKey).toBe('all-ok');
    // A non-Iranian IP means a VPN/proxy is already on: turning it off
    // is offered for speed, not required.
    expect(result.adviceFa).toContain('خاموش کنید');
  });

  it('still advises from reachability when both IP lookups fail', async () => {
    const result = await runNetworkDiagnostics(
      fetchFor({ ipApi: new Error('down'), ipapiCo: new Error('down') }),
    );
    expect(result.ipCountry).toBeNull();
    expect(result.ipCountryCode).toBeNull();
    expect(result.ipAddress).toBeNull();
    expect(result.adviceKey).toBe('all-ok');
  });
});
