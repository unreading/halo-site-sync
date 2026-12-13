import { axiosInstance } from "@halo-dev/api-client";
import { isAxiosError } from "axios";

const base = "/apis/console.api.site-sync.halo.run/v1alpha1";
export interface Settings {
  automatic: boolean;
  minutes: number;
  scopes: string[];
}
export interface Status extends Settings {
  source: string;
  configured: boolean;
  running: boolean;
  history: Array<{ time: string; mode: string; summary: string; details: string[] }>;
}
export type Action = "status" | "preview" | "sync" | "settings";

export async function request(action: Action, signal: AbortSignal, settings?: Settings) {
  const { data } = await axiosInstance.request<Status>({
    url: `${base}/${action}`,
    method: action === "status" ? "GET" : "POST",
    data: action === "settings" ? settings : undefined,
    signal,
    timeout: 30000,
  });
  if (typeof data?.configured !== "boolean" || typeof data.running !== "boolean" ||
      typeof data.automatic !== "boolean" || !Number.isInteger(data.minutes) ||
      !Array.isArray(data.scopes) || !Array.isArray(data.history)) {
    throw new Error("Invalid status");
  }
  return data;
}

export function feedback(error: unknown) {
  if (isAxiosError(error)) {
    switch (error.response?.status) {
      case 401: return "登录已失效，请重新登录 Halo。";
      case 403: return "当前账号没有站点同步管理权限。";
      case 409: return "已有任务正在运行，请刷新状态后再试。";
      case 400: return "请检查同步范围、间隔和主站配置。";
    }
  }
  return "请求失败，请检查网络和插件状态，刷新后再试。";
}
