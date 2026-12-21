import js from "@eslint/js"
import globals from "globals"
import reactHooks from "eslint-plugin-react-hooks"
import reactRefresh from "eslint-plugin-react-refresh"
import tseslint from "typescript-eslint"
import prettier from "eslint-config-prettier"

export default tseslint.config(
  { ignores: ["dist", "node_modules"] },
  {
    extends: [js.configs.recommended, ...tseslint.configs.recommended],
    files: ["src/**/*.{ts,tsx}"],
    languageOptions: {
      ecmaVersion: 2022,
      globals: globals.browser,
    },
    plugins: {
      "react-hooks": reactHooks,
      "react-refresh": reactRefresh,
    },
    rules: {
      ...reactHooks.configs.recommended.rules,
      "react-refresh/only-export-components": ["warn", { allowConstantExport: true }],
      // Tailwind v4 的 space-y-*/space-x-* 编译为 :where(...) 的 margin-block-end，易被子元素 margin:0 / !mb-0 覆盖导致间距丢失
      "no-restricted-syntax": [
        "error",
        {
          selector: 'JSXAttribute[name.name="className"] Literal[value=/\\bspace-[xy]-/]',
          message:
            "禁止使用 Tailwind space-y-*/space-x-*，请改用 flex flex-col gap-* 或 flex gap-*（避免与子元素 margin 冲突导致间距丢失）。",
        },
        {
          selector:
            'JSXAttribute[name.name="className"] TemplateElement[value.raw=/\\bspace-[xy]-/]',
          message:
            "禁止使用 Tailwind space-y-*/space-x-*，请改用 flex flex-col gap-* 或 flex gap-*（避免与子元素 margin 冲突导致间距丢失）。",
        },
      ],
    },
  },
  {
    extends: [js.configs.recommended, ...tseslint.configs.recommended],
    files: ["vite.config.ts"],
    languageOptions: {
      ecmaVersion: 2022,
      globals: globals.node,
    },
  },
  {
    extends: [js.configs.recommended],
    files: ["scripts/**/*.mjs"],
    languageOptions: {
      ecmaVersion: 2022,
      sourceType: "module",
      globals: globals.node,
    },
  },
  prettier,
)
