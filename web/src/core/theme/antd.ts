import { theme, type ThemeConfig } from "antd"
import type { ResolvedTheme } from "@/core/store/app"

export function buildAntdTheme(mode: ResolvedTheme): ThemeConfig {
  return {
    algorithm: mode === "dark" ? theme.darkAlgorithm : theme.defaultAlgorithm,
    token: {
      colorPrimary: "#1677ff",
      borderRadius: 6,
    },
    components: {
      Layout: {
        headerBg: "var(--app-header-bg)",
        bodyBg: "var(--app-body-bg)",
        siderBg: "var(--app-sider-bg)",
        headerPadding: "0 16px",
      },
    },
  }
}
