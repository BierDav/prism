import { describe, expect, test } from "bun:test";
import { LOCAL_HOST_API, PrismError, resolveConfig } from "../src/index.ts";

const files = (map: Record<string, string>) => (path: string) => {
  const text = map[path];
  if (text === undefined) throw new Error(`ENOENT: ${path}`);
  return text;
};

describe("resolveConfig", () => {
  test("PRISM_URL and PRISM_TOKEN win over the settings file", () => {
    const cfg = resolveConfig(
      {},
      {
        env: { PRISM_URL: "https://prism.example/", PRISM_TOKEN: "env-token" },
        readFile: files({ "/etc/prism/client.json": '{"urls":["http://127.0.0.1:9999"],"token_file":"/t"}', "/t": "file" }),
      },
    );
    expect(cfg).toEqual({ url: "https://prism.example", token: "env-token" });
  });

  test("explicit options win over the environment", () => {
    const cfg = resolveConfig({ url: "https://a.example", token: "opt" }, { env: { PRISM_URL: "https://b", PRISM_TOKEN: "env" }, readFile: files({}) });
    expect(cfg).toEqual({ url: "https://a.example", token: "opt" });
  });

  test("falls back to the loopback prism host without a token", () => {
    expect(resolveConfig({}, { env: {}, readFile: files({}) })).toEqual({ url: LOCAL_HOST_API, token: "" });
  });

  test("uses the loopback URL and token file from the settings file", () => {
    const cfg = resolveConfig(
      {},
      {
        env: {},
        readFile: files({
          "/etc/prism/client.json": '{"urls":["https://prism.example","http://127.0.0.1:17412"],"token_file":"/run/token"}',
          "/run/token": "  secret\n",
        }),
      },
    );
    expect(cfg).toEqual({ url: "http://127.0.0.1:17412", token: "secret" });
  });

  test("PRISM_TOKEN_FILE is read when PRISM_TOKEN is unset", () => {
    const cfg = resolveConfig({}, { env: { PRISM_URL: "https://p.example", PRISM_TOKEN_FILE: "/tok" }, readFile: files({ "/tok": "abc\n" }) });
    expect(cfg.token).toBe("abc");
  });

  test("a remote URL without a token is a config error", () => {
    expect(() => resolveConfig({}, { env: { PRISM_URL: "https://p.example" }, readFile: files({}) })).toThrow(PrismError);
    try {
      resolveConfig({}, { env: { PRISM_URL: "https://p.example" }, readFile: files({}) });
    } catch (err) {
      expect((err as PrismError).code).toBe("config");
    }
  });

  test("an unreadable token file fails loudly", () => {
    expect(() => resolveConfig({}, { env: { PRISM_TOKEN_FILE: "/missing" }, readFile: files({}) })).toThrow(/cannot read the Prism token/);
  });

  test("an explicit settings file must exist and parse", () => {
    expect(() => resolveConfig({}, { env: { PRISM_CLIENT_CONFIG: "/nope.json" }, readFile: files({}) })).toThrow(/cannot read \/nope.json/);
    expect(() => resolveConfig({}, { env: { PRISM_CLIENT_CONFIG: "/bad.json" }, readFile: files({ "/bad.json": "{" }) })).toThrow(/\/bad.json/);
  });

  test("an invalid URL is rejected", () => {
    expect(() => resolveConfig({ url: "not a url", token: "t" }, { env: {}, readFile: files({}) })).toThrow(/not a valid URL/);
  });
});
