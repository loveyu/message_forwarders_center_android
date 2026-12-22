export type ShellRuntimeType = "local" | "termux"

export interface TermuxPluginStatus {
  defaultRuntime: ShellRuntimeType
  packageName: string
  serviceClass: string
  resolvedServiceClass: string
  runCommandAction: string
  permission: string
  workDir: string
  resolvedWorkDir: string
  installed: boolean
  versionName?: string
  permissionGranted: boolean
  diagnostic?: string
}

export interface CliCommandSpec {
  name: string
  summary: string
}

export interface CliPluginStatus {
  installed: boolean
  loaded: boolean
  running: boolean
  version: string | null
  soPath: string
  soSizeBytes: number
  socketPath: string
  fgCmdAvailable: boolean
  commandCount: number
  commands: CliCommandSpec[]
  error: string | null
}

export interface TerminalEnvData {
  localShellPath: string
  localShellAvailable: boolean
  interactiveShellPath?: string
  zshAvailable?: boolean
  ptyAvailable: boolean
  ptyError?: string
  activeSessionCount: number
  cliPlugin: CliPluginStatus
  termux: TermuxPluginStatus
}

export interface TerminalSessionInfo {
  id: string
  title: string
  runtime: string
  cwd: string
  pid: number
  rows: number
  cols: number
  alive: boolean
  exitCode: number | null
  createdAtMs: number
  lastActiveAtMs: number
  nextOffset: number
}

export interface TerminalSessionsListData {
  count: number
  sessions: TerminalSessionInfo[]
}

export interface TerminalOutputData {
  id: string
  dataBase64: string
  startOffset: number
  nextOffset: number
  truncated: boolean
  alive: boolean
  exitCode: number | null
}

export interface TerminalExecResultData {
  ok: boolean
  exitCode: number
  stdout: string
  stderr: string
  timedOut: boolean
  truncated: boolean
  durationMs: number
  runtime: string
  error?: string
}
