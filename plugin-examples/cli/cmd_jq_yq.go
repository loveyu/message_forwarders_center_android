package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"strings"

	"github.com/itchyny/gojq"
	"gopkg.in/yaml.v3"
)

func runJq(inv *Invocation) int {
	return runJqOrYq(inv, false)
}

func runYq(inv *Invocation) int {
	return runJqOrYq(inv, true)
}

func runJqOrYq(inv *Invocation, isYaml bool) int {
	rawOut := false
	compact := false
	nullInput := false
	slurp := false
	outFormat := "json"
	if isYaml {
		outFormat = "yaml"
	}

	varNames := []string{}
	varVals := []any{}
	var positional []string

	args := inv.Args
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "--" {
			positional = append(positional, args[i+1:]...)
			break
		}
		if a == "-h" || a == "--help" {
			if isYaml {
				_, _ = fmt.Fprintln(inv.Stdout, "用法: yq [-r] [-c] [-n] [-o json|yaml] '<expr>' [file...]")
			} else {
				_, _ = fmt.Fprintln(inv.Stdout, "用法: jq [-r] [-c] [-n] [-s] [--arg k v] [--argjson k v] '<expr>' [file...]")
			}
			return 0
		}
		switch a {
		case "-r", "--raw-output":
			rawOut = true
		case "-c", "--compact-output":
			compact = true
		case "-n", "--null-input":
			nullInput = true
		case "-s", "--slurp":
			slurp = true
		case "-o", "--output-format":
			if i+1 >= len(args) {
				_, _ = fmt.Fprintf(inv.Stderr, "%s: -o 缺少格式参数 (json|yaml)\n", inv.Cmd)
				return 2
			}
			i++
			outFormat = strings.ToLower(args[i])
		case "--arg":
			if i+2 >= len(args) {
				_, _ = fmt.Fprintf(inv.Stderr, "%s: --arg 需要 2 个参数\n", inv.Cmd)
				return 2
			}
			varNames = append(varNames, "$"+args[i+1])
			varVals = append(varVals, args[i+2])
			i += 2
		case "--argjson":
			if i+2 >= len(args) {
				_, _ = fmt.Fprintf(inv.Stderr, "%s: --argjson 需要 2 个参数\n", inv.Cmd)
				return 2
			}
			var parsed any
			if err := json.Unmarshal([]byte(args[i+2]), &parsed); err != nil {
				_, _ = fmt.Fprintf(inv.Stderr, "%s: --argjson 无效 JSON: %v\n", inv.Cmd, err)
				return 2
			}
			varNames = append(varNames, "$"+args[i+1])
			varVals = append(varVals, parsed)
			i += 2
		default:
			if strings.HasPrefix(a, "-") && len(a) > 1 && !strings.HasPrefix(a, "--") {
				// 支持合并短选项，如 -rc
				handled := true
				for _, ch := range a[1:] {
					switch ch {
					case 'r':
						rawOut = true
					case 'c':
						compact = true
					case 'n':
						nullInput = true
					case 's':
						slurp = true
					case 'S':
						// Go json.Marshal 默认按 key 排序
					default:
						handled = false
					}
				}
				if handled {
					continue
				}
			}
			positional = append(positional, a)
		}
	}

	expr := "."
	var files []string
	if len(positional) >= 1 {
		expr = positional[0]
		files = positional[1:]
	}

	query, err := gojq.Parse(expr)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "%s: 表达式语法错误: %v\n", inv.Cmd, err)
		return 3
	}
	var compileOpts []gojq.CompilerOption
	if len(varNames) > 0 {
		compileOpts = append(compileOpts, gojq.WithVariables(varNames))
	}
	code, err := gojq.Compile(query, compileOpts...)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "%s: 表达式编译失败: %v\n", inv.Cmd, err)
		return 3
	}

	var inputs []any
	if nullInput {
		inputs = []any{nil}
	} else {
		var readers []io.Reader
		if len(files) == 0 {
			readers = []io.Reader{inv.Stdin}
		} else {
			for _, f := range files {
				if f == "-" {
					readers = append(readers, inv.Stdin)
					continue
				}
				data, rErr := os.ReadFile(inv.ResolvePath(f))
				if rErr != nil {
					_, _ = fmt.Fprintf(inv.Stderr, "%s: 无法读取 %s: %v\n", inv.Cmd, f, rErr)
					return 2
				}
				readers = append(readers, bytes.NewReader(data))
			}
		}

		for _, r := range readers {
			if isYaml {
				dec := yaml.NewDecoder(r)
				for {
					var v any
					dErr := dec.Decode(&v)
					if dErr == io.EOF {
						break
					}
					if dErr != nil {
						_, _ = fmt.Fprintf(inv.Stderr, "yq: YAML 解析错误: %v\n", dErr)
						return 4
					}
					inputs = append(inputs, normalizeYamlValue(v))
				}
			} else {
				dec := json.NewDecoder(r)
				dec.UseNumber()
				for {
					var v any
					dErr := dec.Decode(&v)
					if dErr == io.EOF {
						break
					}
					if dErr != nil {
						_, _ = fmt.Fprintf(inv.Stderr, "jq: JSON 解析错误: %v\n", dErr)
						return 4
					}
					inputs = append(inputs, v)
				}
			}
		}
		if slurp {
			inputs = []any{inputs}
		}
	}

	for _, inVal := range inputs {
		iter := code.RunWithContext(inv.Ctx, inVal, varVals...)
		for {
			v, ok := iter.Next()
			if !ok {
				break
			}
			if runErr, isErr := v.(error); isErr {
				_, _ = fmt.Fprintf(inv.Stderr, "%s: %v\n", inv.Cmd, runErr)
				return 5
			}
			if err := writeJqValue(inv.Stdout, v, rawOut, compact, outFormat); err != nil {
				_, _ = fmt.Fprintf(inv.Stderr, "%s: 写入输出失败: %v\n", inv.Cmd, err)
				return 1
			}
		}
	}
	return 0
}

func normalizeYamlValue(v any) any {
	switch x := v.(type) {
	case map[any]any:
		m := make(map[string]any, len(x))
		for k, val := range x {
			m[fmt.Sprint(k)] = normalizeYamlValue(val)
		}
		return m
	case map[string]any:
		m := make(map[string]any, len(x))
		for k, val := range x {
			m[k] = normalizeYamlValue(val)
		}
		return m
	case []any:
		out := make([]any, len(x))
		for i, item := range x {
			out[i] = normalizeYamlValue(item)
		}
		return out
	default:
		return v
	}
}

func writeJqValue(w io.Writer, v any, rawOut, compact bool, outFormat string) error {
	if rawOut {
		if s, ok := v.(string); ok {
			_, err := fmt.Fprintln(w, s)
			return err
		}
	}
	if outFormat == "yaml" {
		b, err := yaml.Marshal(v)
		if err != nil {
			return err
		}
		_, err = w.Write(b)
		return err
	}
	var b []byte
	var err error
	if compact {
		b, err = json.Marshal(v)
	} else {
		b, err = json.MarshalIndent(v, "", "  ")
	}
	if err != nil {
		return err
	}
	_, err = fmt.Fprintln(w, string(b))
	return err
}
