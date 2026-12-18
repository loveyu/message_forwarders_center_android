import { create } from "zustand"
import { persist } from "zustand/middleware"

export type ThemePreference = "auto" | "light" | "dark"
export type ResolvedTheme = "light" | "dark"

export function resolveTheme(pref: ThemePreference): ResolvedTheme {
  if (pref === "dark") return "dark"
  if (pref === "light") return "light"
  return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light"
}

export function applyDomTheme(resolved: ResolvedTheme) {
  const root = document.documentElement
  root.classList.toggle("dark", resolved === "dark")
  root.style.backgroundColor = resolved === "dark" ? "#0a0f1e" : "#f5f5f5"
}

/**
 * 从 URL hash 中提取一次性 #token=<token>（由 Android 端「复制 Web 链接」生成），
 * 读取后立即清除 hash，避免 Token 残留在地址栏或历史记录中。
 */
export function extractHashToken(): string | null {
  const hash = window.location.hash || ""
  const match = hash.match(/(?:^#|&)token=([^&]+)/)
  if (!match) return null
  let token = ""
  try {
    token = decodeURIComponent(match[1]).trim()
  } catch {
    token = ""
  }
  const cleanedHash = hash
    .replace(/(^#|&)token=[^&]+/, "")
    .replace(/^&/, "#")
    .replace(/^#$/, "")
  const nextUrl = `${window.location.pathname}${window.location.search}${cleanedHash}`
  window.history.replaceState(null, "", nextUrl)
  return token || null
}

interface AppState {
  token: string
  theme: ThemePreference
  resolvedTheme: ResolvedTheme
  sidebarCollapsed: boolean
  authPromptOpen: boolean
  /** 为 true 表示当前缺少有效 Token 或刚收到 401，需强制认证并熔断后台轮询。 */
  authRequired: boolean
  setToken: (token: string) => void
  clearToken: () => void
  requireAuth: () => void
  setTheme: (theme: ThemePreference) => void
  syncSystemTheme: () => void
  toggleSidebar: () => void
  setAuthPromptOpen: (open: boolean) => void
}

export const useAppStore = create<AppState>()(
  persist(
    (set, get) => ({
      token: "",
      theme: "auto",
      resolvedTheme: resolveTheme("auto"),
      sidebarCollapsed: false,
      authPromptOpen: false,
      authRequired: false,
      setToken: (raw) => {
        const token = raw.trim()
        set({ token, authPromptOpen: !token, authRequired: !token })
      },
      clearToken: () => set({ token: "", authPromptOpen: true, authRequired: true }),
      requireAuth: () => set({ authPromptOpen: true, authRequired: true }),
      setTheme: (theme) => {
        const resolvedTheme = resolveTheme(theme)
        applyDomTheme(resolvedTheme)
        set({ theme, resolvedTheme })
      },
      syncSystemTheme: () => {
        const { theme } = get()
        if (theme === "auto") {
          const resolvedTheme = resolveTheme("auto")
          applyDomTheme(resolvedTheme)
          set({ resolvedTheme })
        }
      },
      toggleSidebar: () => set((s) => ({ sidebarCollapsed: !s.sidebarCollapsed })),
      setAuthPromptOpen: (open) =>
        set((s) => ({
          authPromptOpen: open || s.authRequired,
        })),
    }),
    {
      name: "flowgate-web-store",
      partialize: (state) => ({
        token: state.token,
        theme: state.theme,
        sidebarCollapsed: state.sidebarCollapsed,
      }),
      onRehydrateStorage: () => (state) => {
        if (!state) {
          applyDomTheme(resolveTheme("auto"))
          const hashToken = extractHashToken()
          if (hashToken) {
            useAppStore.getState().setToken(hashToken)
          } else {
            useAppStore.getState().requireAuth()
          }
          return
        }
        const resolved = resolveTheme(state.theme)
        state.resolvedTheme = resolved
        applyDomTheme(resolved)
        const hashToken = extractHashToken()
        if (hashToken) {
          state.setToken(hashToken)
        } else if (!state.token) {
          state.requireAuth()
        }
      },
    },
  ),
)
