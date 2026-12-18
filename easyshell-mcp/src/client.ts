import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import { projectRun, projectSubmission, readSubmission } from "./chat-projection.js";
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
  executionMode?: "PLAN" | "BUILD";
}

interface RequestOptions {
  idempotencyKey?: string;
  signal?: AbortSignal;
}

const CHAT_RUNS = "/api/v1/ai/chat/runs";
const CHAT_WAIT_MS = 20_000;
export const SCHEDULED_TASKS = "/api/v1/ai/scheduled-tasks";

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

  public async notification(requestId: string, body?: { message: string; channels: string[] }) {
    return this.request(body ? "POST" : "GET", "/api/v1/ai/notifications/deliveries", body, undefined,
      { idempotencyKey: requestId, signal: AbortSignal.timeout(20_000) });
  }

  public async inspection(request: { action: "run" | "lookup"; taskId: number; definitionVersion: number; requestId: string }) {
    const { action, taskId, definitionVersion, requestId } = request;
    const path = `${SCHEDULED_TASKS}/${taskId}/run`;
    const options = { idempotencyKey: requestId, signal: AbortSignal.timeout(20_000) };
    return action === "run"
      ? this.request("POST", path, { definitionVersion }, undefined, options)
      : this.request("GET", path, undefined, { definitionVersion: String(definitionVersion) }, options);
  }

  public async put<T>(path: string, body?: unknown): Promise<T> {
    return this.request<T>("PUT", path, body);
  }

  public async delete<T>(path: string): Promise<T> {
    return this.request<T>("DELETE", path);
  }

  public async getChatSubmission(requestId: string) {
    const value = await this.request("GET", `${CHAT_RUNS}/submission`, undefined, undefined, { idempotencyKey: requestId });
    return projectSubmission(value);
  }

  public async chat(request: ChatRequest, requestId: string = randomUUID()) {
    const signal = AbortSignal.timeout(CHAT_WAIT_MS);
    let submission;
    try {
      const { message, sessionId, targetAgentIds, executionMode } = request;
      const body = { message, sessionId, targetAgentIds, executionMode, enableTools: true };
      const value = await this.request("POST", CHAT_RUNS, body, undefined, { idempotencyKey: requestId, signal });
      submission = readSubmission(value, sessionId);
    } catch (error) {
      if (error instanceof EasyShellError && !signal.aborted && error.statusCode >= 400
        && error.statusCode < 500 && error.statusCode !== 401 && error.statusCode !== 408) {
        throw new EasyShellError("Chat submission rejected.", error.statusCode, error.code);
      }
      return { requestId, status: "UNKNOWN", errorCode: error instanceof EasyShellError ? error.code : undefined };
    }

    const { runId, sessionId, sessionUnavailable } = submission;
    if (!runId || !sessionId || sessionUnavailable) {
      return { requestId, runId, sessionId, status: sessionUnavailable ? "SESSION_UNAVAILABLE" : submission.status };
    }

    const ids = { runId, sessionId };
    let run: ReturnType<typeof projectRun> | undefined;
    try {
      if (submission.run != null) run = projectRun(submission.run, ids, true);
      while (!run?.finalized) {
        await delay(500, undefined, { signal });
        const value = await this.request("GET", `${CHAT_RUNS}/${encodeURIComponent(runId)}`, undefined,
          undefined, { signal });
        run = projectRun(value, ids, true);
      }
      return { requestId, ...run };
    } catch (error) {
      const last = run ?? { ...ids, status: submission.status, finalized: false };
      if (signal.aborted) return { requestId, ...last };
      return { requestId, ...last, statusReadFailed: true,
        statusReadErrorCode: error instanceof EasyShellError ? error.code : undefined };
    }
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
    const requestToken = this.token;
    headers.set("Authorization", `Bearer ${requestToken}`);
    headers.set("Accept", "application/json");
    const chatSubmission = method === "POST" && path === CHAT_RUNS;
    // A redirect or authentication retry can repeat an already accepted mutation.
    const replayable = method === "GET";
    if (chatSubmission) headers.set("X-EasyShell-Relay", "mcp");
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
        redirect: replayable ? "follow" : "error",
      });
    } catch (error) {
      throw new EasyShellError(
        error instanceof Error ? error.message : "Network request failed.",
        0,
        "NETWORK_ERROR",
      );
    }

    if (response.status === 401) {
      if (retryOnUnauthorized && replayable && !options.signal?.aborted) {
        if (this.token === requestToken) await this.refreshOrLogin(options.signal);
        return this.request(method, path, body, params, options, false);
      }
      if (this.token === requestToken) this.token = null;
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
        redirect: "error",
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
        redirect: "error",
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
