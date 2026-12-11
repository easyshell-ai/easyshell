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
        .resolves.toEqual({ requestId, status: "UNKNOWN" });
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
