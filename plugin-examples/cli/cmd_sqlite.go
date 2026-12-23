package main

import (
	"bufio"
	"database/sql"
	"encoding/csv"
	"encoding/json"
	"fmt"
	"strings"

	"golang.org/x/term"
	_ "github.com/mattn/go-sqlite3"
)

func runSqlite(inv *Invocation) int {
	mode := "table"
	showHeaders := true
	var initCmds []string
	var positional []string

	args := inv.Args
	for i := 0; i < len(args); i++ {
		switch args[i] {
		case "-h", "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: sqlite3 [-json|-csv|-header|-noheader] [-cmd SQL] <dbfile|:memory:> [sql]")
			return 0
		case "-json":
			mode = "json"
		case "-csv":
			mode = "csv"
		case "-header":
			showHeaders = true
		case "-noheader":
			showHeaders = false
		case "-cmd":
			if i+1 < len(args) {
				i++
				initCmds = append(initCmds, args[i])
			}
		default:
			positional = append(positional, args[i])
		}
	}

	dsn := ":memory:"
	if len(positional) >= 1 && positional[0] != ":memory:" {
		dsn = inv.ResolvePath(positional[0])
	}

	db, err := sql.Open("sqlite3", dsn)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "sqlite3: 打开数据库失败: %v\n", err)
		return 1
	}
	defer db.Close()

	state := &sqliteSession{db: db, inv: inv, mode: mode, headers: showHeaders}

	for _, c := range initCmds {
		if code := state.execInput(c); code != 0 {
			return code
		}
	}
	if len(positional) >= 2 {
		return state.execInput(strings.Join(positional[1:], " "))
	}

	// 交互模式或管道输入
	interactive := term.IsTerminal(int(inv.Stdin.Fd()))
	if interactive {
		_, _ = fmt.Fprintf(inv.Stdout, "SQLite (%s) 输入 .tables / .schema / .mode json|csv|table|line / .quit\n", dsn)
	}
	scanner := bufio.NewScanner(inv.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)
	var sqlBuf strings.Builder
	exitCode := 0
	for {
		if interactive {
			if sqlBuf.Len() == 0 {
				_, _ = fmt.Fprint(inv.Stdout, "sqlite> ")
			} else {
				_, _ = fmt.Fprint(inv.Stdout, "   ...> ")
			}
		}
		if !scanner.Scan() {
			break
		}
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		if sqlBuf.Len() == 0 && strings.HasPrefix(line, ".") {
			if state.execDotCommand(line) {
				return exitCode
			}
			continue
		}
		sqlBuf.WriteString(line)
		sqlBuf.WriteByte('\n')
		if strings.HasSuffix(line, ";") || !interactive {
			if strings.HasSuffix(line, ";") {
				if rc := state.execSQL(sqlBuf.String()); rc != 0 {
					exitCode = rc
				}
				sqlBuf.Reset()
			}
		}
	}
	if err := scanner.Err(); err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "sqlite3: 读取输入失败: %v\n", err)
		return 1
	}
	if sqlBuf.Len() > 0 {
		if rc := state.execSQL(sqlBuf.String()); rc != 0 {
			exitCode = rc
		}
	}
	return exitCode
}

type sqliteSession struct {
	db      *sql.DB
	inv     *Invocation
	mode    string
	headers bool
}

func (s *sqliteSession) execInput(raw string) int {
	trimmed := strings.TrimSpace(raw)
	if strings.HasPrefix(trimmed, ".") {
		s.execDotCommand(trimmed)
		return 0
	}
	return s.execSQL(trimmed)
}

func (s *sqliteSession) execDotCommand(cmd string) bool {
	fields := strings.Fields(cmd)
	if len(fields) == 0 {
		return false
	}
	switch fields[0] {
	case ".quit", ".exit":
		return true
	case ".tables":
		_ = s.execSQL("SELECT name FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' ORDER BY 1;")
	case ".schema":
		if len(fields) >= 2 {
			tbl := strings.ReplaceAll(fields[1], "'", "''")
			_ = s.execSQL(fmt.Sprintf("SELECT sql FROM sqlite_master WHERE name='%s' AND sql IS NOT NULL;", tbl))
		} else {
			_ = s.execSQL("SELECT sql FROM sqlite_master WHERE sql IS NOT NULL ORDER BY type, name;")
		}
	case ".headers":
		if len(fields) >= 2 {
			s.headers = strings.EqualFold(fields[1], "on")
		}
	case ".mode":
		if len(fields) >= 2 {
			s.mode = strings.ToLower(fields[1])
		}
	default:
		_, _ = fmt.Fprintf(s.inv.Stderr, "sqlite3: 未知点命令 %s\n", fields[0])
	}
	return false
}

func (s *sqliteSession) execSQL(query string) int {
	upper := strings.ToUpper(strings.TrimSpace(query))
	isQuery := strings.HasPrefix(upper, "SELECT") ||
		strings.HasPrefix(upper, "PRAGMA") ||
		strings.HasPrefix(upper, "WITH") ||
		strings.HasPrefix(upper, "EXPLAIN")

	if !isQuery {
		res, err := s.db.ExecContext(s.inv.Ctx, query)
		if err != nil {
			_, _ = fmt.Fprintf(s.inv.Stderr, "sqlite3: %v\n", err)
			return 1
		}
		if n, e := res.RowsAffected(); e == nil && n > 0 {
			_, _ = fmt.Fprintf(s.inv.Stdout, "OK (%d rows affected)\n", n)
		}
		return 0
	}

	rows, err := s.db.QueryContext(s.inv.Ctx, query)
	if err != nil {
		_, _ = fmt.Fprintf(s.inv.Stderr, "sqlite3: %v\n", err)
		return 1
	}
	defer rows.Close()

	cols, err := rows.Columns()
	if err != nil {
		_, _ = fmt.Fprintf(s.inv.Stderr, "sqlite3: %v\n", err)
		return 1
	}

	var allRows [][]any
	for rows.Next() {
		rawVals := make([]any, len(cols))
		ptrs := make([]any, len(cols))
		for i := range rawVals {
			ptrs[i] = &rawVals[i]
		}
		if err := rows.Scan(ptrs...); err != nil {
			_, _ = fmt.Fprintf(s.inv.Stderr, "sqlite3: %v\n", err)
			return 1
		}
		for i, v := range rawVals {
			if b, ok := v.([]byte); ok {
				rawVals[i] = string(b)
			}
		}
		allRows = append(allRows, rawVals)
	}
	if err := rows.Err(); err != nil {
		_, _ = fmt.Fprintf(s.inv.Stderr, "sqlite3: %v\n", err)
		return 1
	}

	switch s.mode {
	case "json":
		objs := make([]map[string]any, 0, len(allRows))
		for _, r := range allRows {
			m := make(map[string]any, len(cols))
			for i, c := range cols {
				m[c] = r[i]
			}
			objs = append(objs, m)
		}
		b, _ := json.MarshalIndent(objs, "", "  ")
		_, _ = fmt.Fprintln(s.inv.Stdout, string(b))
	case "csv":
		w := csv.NewWriter(s.inv.Stdout)
		if s.headers {
			_ = w.Write(cols)
		}
		for _, r := range allRows {
			rec := make([]string, len(r))
			for i, v := range r {
				if v != nil {
					rec[i] = fmt.Sprint(v)
				}
			}
			_ = w.Write(rec)
		}
		w.Flush()
	case "line":
		for idx, r := range allRows {
			if idx > 0 {
				_, _ = fmt.Fprintln(s.inv.Stdout)
			}
			for i, c := range cols {
				_, _ = fmt.Fprintf(s.inv.Stdout, "%s = %v\n", c, formatCell(r[i]))
			}
		}
	default:
		if s.headers {
			_, _ = fmt.Fprintln(s.inv.Stdout, strings.Join(cols, " | "))
		}
		for _, r := range allRows {
			cells := make([]string, len(r))
			for i, v := range r {
				cells[i] = formatCell(v)
			}
			_, _ = fmt.Fprintln(s.inv.Stdout, strings.Join(cells, " | "))
		}
	}
	return 0
}

func formatCell(v any) string {
	if v == nil {
		return "NULL"
	}
	return fmt.Sprint(v)
}
