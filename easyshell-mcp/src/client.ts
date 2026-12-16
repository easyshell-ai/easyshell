import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import type { EasyShellConfig } from "./config.js";
import { EasyShellError, mapHttpError } from "./errors.js";

interface ApiEnvelope<T> {
  code: number;
  message: string;
  data: T;
}

interface LoginResponse {
  accessToken: string;
  refreshToken: string;
}

interface ChatRequest {
  message: string;
  sessionId?: string;
  targetAgentIds?: string[];
  skipPlanning?: boolean;
  executionMode?: "PLAN" | "BUILD";
}

interface ChatRun {
  status: string;
  content?: string;
  contentTruncated?: boolean;
  error?: string | null;
  presentationEvents?: { workflowDraftResult?: unknown }[];
}

interface ChatSubmission {
  status: string;
  retryable?: boolean;
  runId: string | null;
  sessionId: string | null;
  run: ChatRun | null;
  canRetire?: boolean;
  sessionUnavailable?: boolean;
}

interface RequestOptions {
  idempotencyKey?: string;
  signal?: AbortSignal;
}

const CHAT_RUNS = "/api/v1/ai/chat/runs";
const CHAT_WAIT_MS = 20_000;

export class EasyShellClient {
  private readonly config: EasyShellConfig;
  private token: string | null = null;
  private refreshToken: string | null = null;

  public constructor(config: EasyShellConfig) {
    this.config = config;
  }

  public async get<T>(path: string, params?: Record<string, string>): Promise<T> {
    return this.request<T>("GET", path, undefined, params);
  }

  public async post<T>(path: string, body?: unknown): Promise<T> {
    return this.request<T>("POST", path, body);
  }

  public async put<T>(path: string, body?: unknown): Promise<T> {
    return this.request<T>("PUT", path, body);
  }

  public async delete<T>(path: string): Promise<T> {
    return this.request<T>("DELETE", path);
  }

  public async getChatSubmission(requestId: string): Promise<ChatSubmission> {
    return this.request("GET", `${CHAT_RUNS}/submission`, undefined, undefined, { idempotencyKey: requestId });
  }

  public async chat(request: ChatRequest, requestId: string = randomUUID()) {
    const signal = AbortSignal.timeout(CHAT_WAIT_MS);
    let submission: ChatSubmission;
    try {
      submission = await this.request<ChatSubmission>("POST", CHAT_RUNS, { ...request, enableTools: true },
        undefined, { idempotencyKey: requestId, signal });
    } catch (error) {
      if (!signal.aborted && (!(error instanceof EasyShellError)
        || (error.statusCode > 0 && error.statusCode < 500 && error.code !== "INVALID_RESPONSE"))) {
        throw error;
      }
      return { requestId, status: "UNKNOWN" };
    }

    const { runId, sessionId, sessionUnavailable } = submission;
    if (!runId || sessionUnavailable) {
      return { requestId, runId, sessionId, status: sessionUnavailable ? "SESSION_UNAVAILABLE" : submission.status };
    }

    let run = submission.run;
    let statusReadFailed = false;
    try {
      while (!run || run.status === "RUNNING" || run.status === "STOPPING") {
        await delay(500, undefined, { signal });
        run = await this.request<ChatRun>("GET", `${CHAT_RUNS}/${encodeURIComponent(runId)}`, undefined,
          undefined, { signal });
      }
    } catch (error) {
      // Keep the last known run and request ID so a connection failure never forces a new submission.
      if (!signal.aborted && !(error instanceof EasyShellError)) throw error;
      statusReadFailed = !signal.aborted;
    }
    return {
      requestId, runId, sessionId, status: run?.status ?? submission.status,
      content: run?.content, contentTruncated: run?.contentTruncated, error: run?.error,
      toolResults: run?.presentationEvents?.flatMap(event => event.workflowDraftResult ? [event.workflowDraftResult] : []),
      ...(statusReadFailed ? { statusReadFailed } : {}),
    };
  }

  private async request<T>(
    method: "GET" | "POST" | "PUT" | "DELETE",
    path: string,
    body?: unknown,
    params?: Record<string, string>,
    options: RequestOptions = {},
    retryOnUnauthorized = true,
  ): Promise<T> {
    // Defence in depth: every call goes through a fixed API prefix and must not contain
    // traversal segments, so a bad id can never rewrite the request target. Validated before
    // any network activity so a malformed path can never trigger an authenticated request.
    if (!path.startsWith("/api/") || path.includes("..") || path.includes("\\")) {
      throw new EasyShellError(`Refusing to request unsupported path: ${path}`, 0, "INVALID_PATH");
    }

    await this.ensureAuthenticated(options.signal);

    const url = new URL(path, this.config.url);
    if (params) {
      for (const [key, value] of Object.entries(params)) {
        url.searchParams.set(key, value);
      }
    }

    const headers = new Headers();
    headers.set("Authorization", `Bearer ${this.token}`);
    headers.set("Accept", "application/json");
    if (method === "POST" && path === CHAT_RUNS) headers.set("X-EasyShell-Relay", "mcp");
    if (options.idempotencyKey) headers.set("Idempotency-Key", options.idempotencyKey);
    if (body !== undefined) {
      headers.set("Content-Type", "application/json");
    }

    let response: Response;
    try {
      response = await fetch(url, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: options.signal,
      });
    } catch (error) {
      throw new EasyShellError(
        error instanceof Error ? error.message : "Network request failed.",
        0,
        "NETWORK_ERROR",
      );
    }

    if (response.status === 401 && retryOnUnauthorized) {
      await this.refreshOrLogin(options.signal);
      return this.request(method, path, body, params, options, false);
    }

    const responseBody = await this.parseJson(response);
    if (!response.ok) {
      throw mapHttpError(response.status, responseBody);
    }

    if (!this.isEnvelope(responseBody)) {
      throw new EasyShellError("Unexpected API response format.", response.status, "INVALID_RESPONSE");
    }

    if (responseBody.code !== 200) {
      if (responseBody.code >= 400 && responseBody.code < 600) {
        throw mapHttpError(responseBody.code, responseBody);
      }
      throw new EasyShellError(responseBody.message || "EasyShell API returned an error.", response.status, "API_ERROR");
    }

    return responseBody.data as T;
  }

  private async ensureAuthenticated(signal?: AbortSignal): Promise<void> {
    if (this.token) {
      return;
    }
    await this.login(signal);
  }

  private async login(signal?: AbortSignal): Promise<void> {
    const endpoint = new URL("/api/v1/auth/login", this.config.url);
    let response: Response;
    try {
      response = await fetch(endpoint, {
        method: "POST",
        signal,
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json",
        },
        body: JSON.stringify({
          username: this.config.username,
          password: this.config.password,
        }),
      });
    } catch (error) {
      throw new EasyShellError(
        error instanceof Error ? error.message : "Authentication request failed.",
        0,
        "NETWORK_ERROR",
      );
    }

    const body = await this.parseJson(response);
    if (!response.ok) {
      throw mapHttpError(response.status, body);
    }

    if (!this.isEnvelope(body) || body.code !== 200 || !this.isLoginResponse(body.data)) {
      throw new EasyShellError("Invalid login response from EasyShell API.", response.status, "INVALID_AUTH_RESPONSE");
    }

    this.token = body.data.accessToken;
    this.refreshToken = body.data.refreshToken;
  }

  private async refreshOrLogin(signal?: AbortSignal): Promise<void> {
    if (!this.refreshToken) {
      this.token = null;
      await this.login(signal);
      return;
    }

    const endpoint = new URL("/api/v1/auth/refresh", this.config.url);
    let response: Response;
    try {
      response = await fetch(endpoint, {
        method: "POST",
        signal,
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json",
        },
        body: JSON.stringify({
          refreshToken: this.refreshToken,
        }),
      });
    } catch {
      this.token = null;
      await this.login(signal);
      return;
    }

    const body = await this.parseJson(response);
    if (!response.ok || !this.isEnvelope(body) || body.code !== 200 || !this.isLoginResponse(body.data)) {
      this.token = null;
      await this.login(signal);
      return;
    }

    this.token = body.data.accessToken;
    this.refreshToken = body.data.refreshToken;
  }

  private async parseJson(response: Response): Promise<unknown> {
    let text: string;
    try {
      text = await response.text();
    } catch {
      throw new EasyShellError("EasyShell response body could not be read.", 0, "NETWORK_ERROR");
    }
    if (!text.trim()) {
      return {};
    }

    try {
      return JSON.parse(text) as unknown;
    } catch {
      // A non-JSON body is an error page, a proxy message or a stack trace: summarise it
      // instead of forwarding the raw text (which can contain internal details).
      const snippet = text.slice(0, 200).replace(/\s+/g, " ").trim();
      return {
        message: `EasyShell returned a non-JSON response (HTTP ${response.status}): ${snippet}`,
      };
    }
  }

  private isEnvelope<T>(value: unknown): value is ApiEnvelope<T> {
    if (typeof value !== "object" || value === null) {
      return false;
    }

    const candidate = value as Partial<ApiEnvelope<T>>;
    return (
      typeof candidate.code === "number" &&
      typeof candidate.message === "string" &&
      Object.prototype.hasOwnProperty.call(candidate, "data")
    );
  }

  private isLoginResponse(value: unknown): value is LoginResponse {
    if (typeof value !== "object" || value === null) {
      return false;
    }

    const candidate = value as Partial<LoginResponse> & { token?: unknown };
    const accessToken =
      typeof candidate.accessToken === "string"
        ? candidate.accessToken
        : typeof candidate.token === "string"
          ? candidate.token
          : null;
    return accessToken !== null && typeof candidate.refreshToken === "string";
  }
}
