import { describe, expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";

const config = {
  url: "http://localhost:18080",
  username: "easyshell",
  password: "not-a-real-password",
};

describe("EasyShellClient path handling", () => {
  const client = new EasyShellClient(config);

  it("rejects traversal segments in request paths", async () => {
    // new URL("/api/v1/host/../../../api/v1/user/list", base) resolves to /api/v1/user/list,
    // so the client refuses anything that is not a plain /api/... path.
    await expect(client.get("/api/v1/host/../../../api/v1/user/list")).rejects.toMatchObject({
      code: "INVALID_PATH",
    });
    await expect(client.get("/etc/passwd")).rejects.toMatchObject({ code: "INVALID_PATH" });
  });

  it("rejects backslash based traversal", async () => {
    await expect(client.get("/api/v1/host/..\\..\\v3/api-docs")).rejects.toMatchObject({
      code: "INVALID_PATH",
    });
  });
});

describe("EasyShellClient response handling", () => {
  function stubApiResponse(response: Response) {
    vi.stubGlobal("fetch", vi.fn()
      .mockResolvedValueOnce(Response.json({
        code: 200, message: "", data: { accessToken: "test-token", refreshToken: "test-refresh" },
      }))
      .mockResolvedValueOnce(response));
  }

  it.each(["post", "put", "delete"] as const)("never repeats an unkeyed %s after a 401 or follows a redirect", async method => {
    stubApiResponse(new Response(null, { status: 401 }));
    const client = new EasyShellClient(config);
    try {
      await expect(client[method]("/api/v1/tag/1")).rejects.toMatchObject({ code: "AUTH_EXPIRED" });
      expect(fetch).toHaveBeenCalledTimes(2);
      expect(fetch).toHaveBeenNthCalledWith(2, expect.any(URL), expect.objectContaining({
        method: method.toUpperCase(), redirect: "error",
      }));
      vi.mocked(fetch).mockResolvedValueOnce(Response.json({
        code: 200, message: "", data: { accessToken: "new-token", refreshToken: "new-refresh" },
      })).mockResolvedValueOnce(Response.json({ code: 200, message: "", data: [] }));
      await expect(client.get("/api/v1/tag")).resolves.toEqual([]);
      expect(fetch).toHaveBeenCalledTimes(4);
      expect(vi.mocked(fetch).mock.calls.map(([, options]) => options?.redirect))
        .toEqual(["error", "error", "error", "follow"]);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("only retries a read once on a transport 401 and never retries an envelope 401", async () => {
    stubApiResponse(new Response(null, { status: 401 }));
    const client = new EasyShellClient(config);
    try {
      vi.mocked(fetch).mockResolvedValueOnce(Response.json({
        code: 200, message: "", data: { accessToken: "renewed-token", refreshToken: "renewed-refresh" },
      })).mockResolvedValueOnce(new Response(null, { status: 401 }));
      await expect(client.get("/api/v1/tag")).rejects.toMatchObject({ code: "AUTH_EXPIRED" });
      expect(vi.mocked(fetch).mock.calls.map(([url]) => new URL(String(url)).pathname))
        .toEqual(["/api/v1/auth/login", "/api/v1/tag", "/api/v1/auth/refresh", "/api/v1/tag"]);
      expect(vi.mocked(fetch).mock.calls[2][1]?.redirect).toBe("error");
      stubApiResponse(Response.json({ code: 401, message: "", data: null }));
      await expect(new EasyShellClient(config).get("/api/v1/tag")).rejects.toMatchObject({ code: "AUTH_EXPIRED" });
      expect(fetch).toHaveBeenCalledTimes(2);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("recognizes an approval gate reported in an HTTP 200 API envelope", async () => {
    stubApiResponse(Response.json({ code: 449, message: "Review required", data: null }));
    try {
      await expect(new EasyShellClient(config).post("/api/v1/task", {})).rejects.toMatchObject({
        statusCode: 449,
        code: "APPROVAL_REQUIRED",
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("returns the same chat request ID when the acknowledgement body cannot be read", async () => {
    const brokenBody = new ReadableStream({
      start(controller) {
        controller.error(new Error("connection closed while reading the body"));
      },
    });
    stubApiResponse(new Response(brokenBody));
    try {
      const requestId = "original-request-id";
      await expect(new EasyShellClient(config).chat({ message: "Summarize status" }, requestId))
        .resolves.toEqual({ requestId, status: "UNKNOWN", errorCode: "NETWORK_ERROR" });
      expect(fetch).toHaveBeenCalledTimes(2);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it.each([
    [401, "AUTH_EXPIRED"], [503, "CHAT_UNAVAILABLE"], [408, "HTTP_ERROR"],
  ] as const)("never replays a chat POST after an HTTP 200 envelope with code %i", async (code, errorCode) => {
    stubApiResponse(Response.json({ code, message: "private failure", data: null,
      errorCode: code === 503 ? errorCode : undefined }));
    try {
      const requestId = "original-request-id";
      await expect(new EasyShellClient(config).chat({ message: "Summarize status" }, requestId))
        .resolves.toEqual({ requestId, status: "UNKNOWN", errorCode });
      expect(fetch).toHaveBeenCalledTimes(2);
      expect(fetch).toHaveBeenLastCalledWith(expect.any(URL), expect.objectContaining({ method: "POST", redirect: "error" }));
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it.each([
    { status: "UNKNOWN", runId: null, sessionId: null, run: null },
    { status: "ASSOCIATED", runId: "run_1", sessionId: "other", run: {
      runId: "run_1", sessionId: "other", status: "COMPLETED", finalized: true, content: "private",
    } },
    null,
  ])("keeps the caller key without replaying an uncertain or misbound receipt: %j", async data => {
    stubApiResponse(Response.json({ code: 200, message: "", data }));
    try {
      const requestId = "original-request-id";
      const input = { message: "Summarize status", sessionId: "session_1" };
      const result = await new EasyShellClient(config).chat(input, requestId);
      expect(result).toMatchObject({ requestId, status: "UNKNOWN" });
      expect(result).not.toHaveProperty("content");
      expect(result).not.toHaveProperty("toolResults");
      expect(fetch).toHaveBeenCalledTimes(2);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("keeps the last verified metadata when the polled session differs from the receipt", async () => {
    const ids = { runId: "run_1", sessionId: "session_1" };
    const run = { ...ids, status: "FAILED", finalized: false, errorCode: "MODEL_UNAVAILABLE" };
    const requestId = "original-request-id";
    const envelope = (data: unknown) => Response.json({ code: 200, message: "", data });
    stubApiResponse(envelope({ ...ids, status: "ASSOCIATED", run: { ...run, error: "private", content: "partial" } }));
    vi.mocked(fetch).mockResolvedValueOnce(envelope({
      ...ids, sessionId: "another", status: "COMPLETED", finalized: true, content: "other session",
    }));
    try {
      await expect(new EasyShellClient(config).chat({ message: "Summarize status" }, requestId))
        .resolves.toEqual({ requestId, ...run, statusReadFailed: true, statusReadErrorCode: "INVALID_RESPONSE" });
      expect(fetch).toHaveBeenCalledTimes(3);
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe("normalizeUrl (via loadConfig)", () => {
  it("requires https for remote servers", async () => {
    const { loadConfig } = await import("../src/config.js");
    const previous = { ...process.env };
    try {
      process.env.EASYSHELL_URL = "http://easyshell.example.com";
      process.env.EASYSHELL_USER = "easyshell";
      process.env.EASYSHELL_PASS = "x";
      expect(() => loadConfig()).toThrow(/https/i);
    } finally {
      process.env = previous;
    }
  });

  it("allows http for loopback", async () => {
    const { loadConfig } = await import("../src/config.js");
    const previous = { ...process.env };
    try {
      process.env.EASYSHELL_URL = "http://localhost:18080/";
      process.env.EASYSHELL_USER = "easyshell";
      process.env.EASYSHELL_PASS = "x";
      expect(loadConfig().url).toBe("http://localhost:18080");
    } finally {
      process.env = previous;
    }
  });
});
