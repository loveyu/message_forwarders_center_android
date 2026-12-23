package main

import (
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	git "github.com/go-git/go-git/v5"
	"github.com/go-git/go-git/v5/config"
	"github.com/go-git/go-git/v5/plumbing"
	"github.com/go-git/go-git/v5/plumbing/object"
	"github.com/go-git/go-git/v5/plumbing/transport"
	"github.com/go-git/go-git/v5/plumbing/transport/http"
	gitssh "github.com/go-git/go-git/v5/plumbing/transport/ssh"
	"golang.org/x/crypto/ssh"
)

func runGit(inv *Invocation) int {
	repoDir := inv.Cwd
	args := inv.Args
	// 支持前置 -C <dir>
	for len(args) >= 2 && args[0] == "-C" {
		repoDir = inv.ResolvePath(args[1])
		args = args[2:]
	}
	if len(args) == 0 || args[0] == "-h" || args[0] == "--help" {
		_, _ = fmt.Fprintln(inv.Stdout, "用法: git [-C dir] <init|clone|status|log|diff|add|commit|branch|checkout|pull|push|fetch|remote|rev-parse|tag> [args...]")
		return 0
	}
	if args[0] == "--version" || args[0] == "-v" {
		_, _ = fmt.Fprintf(inv.Stdout, "git version (go-git %s)\n", pluginVersion)
		return 0
	}

	sub := args[0]
	subArgs := args[1:]
	switch sub {
	case "init":
		return gitInit(inv, repoDir, subArgs)
	case "clone":
		return gitClone(inv, repoDir, subArgs)
	case "status":
		return gitStatus(inv, repoDir)
	case "log":
		return gitLog(inv, repoDir, subArgs)
	case "add":
		return gitAdd(inv, repoDir, subArgs)
	case "commit":
		return gitCommit(inv, repoDir, subArgs)
	case "branch":
		return gitBranch(inv, repoDir)
	case "checkout":
		return gitCheckout(inv, repoDir, subArgs)
	case "pull":
		return gitPull(inv, repoDir)
	case "push":
		return gitPush(inv, repoDir)
	case "fetch":
		return gitFetch(inv, repoDir)
	case "remote":
		return gitRemote(inv, repoDir, subArgs)
	case "rev-parse":
		return gitRevParse(inv, repoDir, subArgs)
	case "tag":
		return gitTag(inv, repoDir)
	default:
		_, _ = fmt.Fprintf(inv.Stderr, "git: 暂不支持子命令 '%s'\n", sub)
		return 1
	}
}

func openGitRepo(dir string) (*git.Repository, error) {
	return git.PlainOpenWithOptions(dir, &git.PlainOpenOptions{DetectDotGit: true})
}

func resolveGitAuth(inv *Invocation, rawURL string) transport.AuthMethod {
	if strings.HasPrefix(rawURL, "git@") || strings.HasPrefix(rawURL, "ssh://") {
		keyPath := inv.Getenv("GIT_SSH_KEY")
		candidates := []string{}
		if keyPath != "" {
			candidates = append(candidates, inv.ResolvePath(keyPath))
		} else if home := inv.Getenv("HOME"); home != "" {
			candidates = append(
				candidates,
				filepath.Join(home, ".ssh", "id_ed25519"),
				filepath.Join(home, ".ssh", "id_rsa"),
			)
		}
		for _, kp := range candidates {
			if _, err := os.Stat(kp); err != nil {
				continue
			}
			auth, err := gitssh.NewPublicKeysFromFile("git", kp, inv.Getenv("GIT_SSH_PASS"))
			if err == nil {
				auth.HostKeyCallback = ssh.InsecureIgnoreHostKey()
				return auth
			}
		}
		return nil
	}
	if u, err := url.Parse(rawURL); err == nil && u.User != nil {
		pw, _ := u.User.Password()
		return &http.BasicAuth{Username: u.User.Username(), Password: pw}
	}
	if token := inv.Getenv("GIT_TOKEN"); token != "" {
		user := inv.Getenv("GIT_USER")
		if user == "" {
			user = "oauth2"
		}
		return &http.BasicAuth{Username: user, Password: token}
	}
	if user := inv.Getenv("GIT_USER"); user != "" {
		return &http.BasicAuth{Username: user, Password: inv.Getenv("GIT_PASS")}
	}
	return nil
}

func gitInit(inv *Invocation, repoDir string, args []string) int {
	target := repoDir
	if len(args) > 0 {
		target = inv.ResolvePath(args[0])
	}
	if _, err := git.PlainInit(target, false); err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git init: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(inv.Stdout, "Initialized empty Git repository in %s/.git/\n", target)
	return 0
}

func gitClone(inv *Invocation, repoDir string, args []string) int {
	depth := 0
	branch := ""
	var pos []string
	for i := 0; i < len(args); i++ {
		switch args[i] {
		case "--depth":
			if i+1 < len(args) {
				i++
				depth, _ = strconv.Atoi(args[i])
			}
		case "-b", "--branch":
			if i+1 < len(args) {
				i++
				branch = args[i]
			}
		default:
			pos = append(pos, args[i])
		}
	}
	if len(pos) == 0 {
		_, _ = fmt.Fprintln(inv.Stderr, "用法: git clone [--depth N] [-b branch] <url> [dir]")
		return 2
	}
	repoURL := pos[0]
	targetDir := ""
	if len(pos) >= 2 {
		targetDir = inv.ResolvePath(pos[1])
	} else {
		base := strings.TrimSuffix(filepath.Base(strings.TrimRight(repoURL, "/")), ".git")
		if base == "" || base == "." {
			base = "repo"
		}
		targetDir = filepath.Join(repoDir, base)
	}
	opts := &git.CloneOptions{
		URL:          repoURL,
		Depth:        depth,
		Progress:     inv.Stderr,
		Auth:         resolveGitAuth(inv, repoURL),
		ProxyOptions: inv.GitProxyOptions(repoURL),
	}
	if branch != "" {
		opts.ReferenceName = plumbing.NewBranchReferenceName(branch)
		opts.SingleBranch = true
	}
	if _, err := git.PlainCloneContext(inv.Ctx, targetDir, false, opts); err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git clone: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(inv.Stdout, "Cloned into '%s'\n", targetDir)
	return 0
}

func gitStatus(inv *Invocation, repoDir string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git status: %v\n", err)
		return 128
	}
	if head, hErr := r.Head(); hErr == nil {
		_, _ = fmt.Fprintf(inv.Stdout, "On branch %s\n", head.Name().Short())
	}
	wt, err := r.Worktree()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git status: %v\n", err)
		return 1
	}
	st, err := wt.Status()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git status: %v\n", err)
		return 1
	}
	if st.IsClean() {
		_, _ = fmt.Fprintln(inv.Stdout, "nothing to commit, working tree clean")
		return 0
	}
	_, _ = fmt.Fprint(inv.Stdout, st.String())
	return 0
}

func gitLog(inv *Invocation, repoDir string, args []string) int {
	limit := 20
	oneline := false
	for i := 0; i < len(args); i++ {
		switch {
		case args[i] == "--oneline":
			oneline = true
		case args[i] == "-n" && i+1 < len(args):
			i++
			limit, _ = strconv.Atoi(args[i])
		case strings.HasPrefix(args[i], "-n") && len(args[i]) > 2:
			limit, _ = strconv.Atoi(args[i][2:])
		case strings.HasPrefix(args[i], "-") && len(args[i]) > 1:
			if n, err := strconv.Atoi(args[i][1:]); err == nil && n > 0 {
				limit = n
			}
		}
	}
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git log: %v\n", err)
		return 128
	}
	iter, err := r.Log(&git.LogOptions{})
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git log: %v\n", err)
		return 1
	}
	count := 0
	_ = iter.ForEach(func(c *object.Commit) error {
		if limit > 0 && count >= limit {
			return errors.New("stop")
		}
		count++
		if oneline {
			firstLine := strings.SplitN(strings.TrimSpace(c.Message), "\n", 2)[0]
			_, _ = fmt.Fprintf(inv.Stdout, "%s %s\n", c.Hash.String()[:7], firstLine)
		} else {
			_, _ = fmt.Fprintf(inv.Stdout, "commit %s\nAuthor: %s <%s>\nDate:   %s\n\n    %s\n\n",
				c.Hash.String(), c.Author.Name, c.Author.Email,
				c.Author.When.Format(time.RFC3339), strings.TrimSpace(c.Message))
		}
		return nil
	})
	return 0
}

func gitAdd(inv *Invocation, repoDir string, args []string) int {
	if len(args) == 0 {
		_, _ = fmt.Fprintln(inv.Stderr, "用法: git add <path|.|-A>")
		return 2
	}
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git add: %v\n", err)
		return 128
	}
	wt, err := r.Worktree()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git add: %v\n", err)
		return 1
	}
	for _, p := range args {
		if p == "-A" || p == "--all" || p == "." {
			if err := wt.AddWithOptions(&git.AddOptions{All: true}); err != nil {
				_, _ = fmt.Fprintf(inv.Stderr, "git add: %v\n", err)
				return 1
			}
			continue
		}
		if _, err := wt.Add(p); err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "git add %s: %v\n", p, err)
			return 1
		}
	}
	return 0
}

func gitCommit(inv *Invocation, repoDir string, args []string) int {
	msg := ""
	addAll := false
	for i := 0; i < len(args); i++ {
		switch args[i] {
		case "-m":
			if i+1 < len(args) {
				i++
				msg = args[i]
			}
		case "-a":
			addAll = true
		case "-am":
			addAll = true
			if i+1 < len(args) {
				i++
				msg = args[i]
			}
		}
	}
	if msg == "" {
		_, _ = fmt.Fprintln(inv.Stderr, "用法: git commit [-a] -m \"message\"")
		return 2
	}
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git commit: %v\n", err)
		return 128
	}
	wt, err := r.Worktree()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git commit: %v\n", err)
		return 1
	}
	authorName := inv.Getenv("GIT_AUTHOR_NAME")
	if authorName == "" {
		authorName = "FlowGate"
	}
	authorEmail := inv.Getenv("GIT_AUTHOR_EMAIL")
	if authorEmail == "" {
		authorEmail = "flowgate@local"
	}
	hash, err := wt.Commit(msg, &git.CommitOptions{
		All: addAll,
		Author: &object.Signature{
			Name:  authorName,
			Email: authorEmail,
			When:  time.Now(),
		},
	})
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git commit: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(inv.Stdout, "[%s] %s\n", hash.String()[:7], msg)
	return 0
}

func gitBranch(inv *Invocation, repoDir string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git branch: %v\n", err)
		return 128
	}
	headName := ""
	if h, e := r.Head(); e == nil {
		headName = h.Name().Short()
	}
	iter, err := r.Branches()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git branch: %v\n", err)
		return 1
	}
	_ = iter.ForEach(func(ref *plumbing.Reference) error {
		prefix := "  "
		if ref.Name().Short() == headName {
			prefix = "* "
		}
		_, _ = fmt.Fprintf(inv.Stdout, "%s%s\n", prefix, ref.Name().Short())
		return nil
	})
	return 0
}

func gitCheckout(inv *Invocation, repoDir string, args []string) int {
	create := false
	target := ""
	for i := 0; i < len(args); i++ {
		if args[i] == "-b" {
			create = true
		} else {
			target = args[i]
		}
	}
	if target == "" {
		_, _ = fmt.Fprintln(inv.Stderr, "用法: git checkout [-b] <branch>")
		return 2
	}
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git checkout: %v\n", err)
		return 128
	}
	wt, err := r.Worktree()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git checkout: %v\n", err)
		return 1
	}
	if err := wt.Checkout(&git.CheckoutOptions{
		Branch: plumbing.NewBranchReferenceName(target),
		Create: create,
	}); err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git checkout: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(inv.Stdout, "Switched to branch '%s'\n", target)
	return 0
}

func firstRemoteURL(r *git.Repository) string {
	rem, err := r.Remote("origin")
	if err == nil && len(rem.Config().URLs) > 0 {
		return rem.Config().URLs[0]
	}
	return ""
}

func gitPull(inv *Invocation, repoDir string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git pull: %v\n", err)
		return 128
	}
	wt, err := r.Worktree()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git pull: %v\n", err)
		return 1
	}
	remoteURL := firstRemoteURL(r)
	err = wt.PullContext(inv.Ctx, &git.PullOptions{
		RemoteName:   "origin",
		Progress:     inv.Stderr,
		Auth:         resolveGitAuth(inv, remoteURL),
		ProxyOptions: inv.GitProxyOptions(remoteURL),
	})
	if errors.Is(err, git.NoErrAlreadyUpToDate) {
		_, _ = fmt.Fprintln(inv.Stdout, "Already up to date.")
		return 0
	}
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git pull: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintln(inv.Stdout, "Updated successfully.")
	return 0
}

func gitPush(inv *Invocation, repoDir string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git push: %v\n", err)
		return 128
	}
	remoteURL := firstRemoteURL(r)
	err = r.PushContext(inv.Ctx, &git.PushOptions{
		RemoteName:   "origin",
		Progress:     inv.Stderr,
		Auth:         resolveGitAuth(inv, remoteURL),
		ProxyOptions: inv.GitProxyOptions(remoteURL),
	})
	if errors.Is(err, git.NoErrAlreadyUpToDate) {
		_, _ = fmt.Fprintln(inv.Stdout, "Everything up-to-date")
		return 0
	}
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git push: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintln(inv.Stdout, "Pushed successfully.")
	return 0
}

func gitFetch(inv *Invocation, repoDir string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git fetch: %v\n", err)
		return 128
	}
	remoteURL := firstRemoteURL(r)
	err = r.FetchContext(inv.Ctx, &git.FetchOptions{
		RemoteName:   "origin",
		Progress:     inv.Stderr,
		Auth:         resolveGitAuth(inv, remoteURL),
		ProxyOptions: inv.GitProxyOptions(remoteURL),
	})
	if errors.Is(err, git.NoErrAlreadyUpToDate) {
		return 0
	}
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git fetch: %v\n", err)
		return 1
	}
	return 0
}

func gitRemote(inv *Invocation, repoDir string, args []string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git remote: %v\n", err)
		return 128
	}
	if len(args) >= 3 && args[0] == "add" {
		if _, err := r.CreateRemote(&config.RemoteConfig{Name: args[1], URLs: []string{args[2]}}); err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "git remote add: %v\n", err)
			return 1
		}
		return 0
	}
	verbose := len(args) > 0 && (args[0] == "-v" || args[0] == "--verbose")
	remotes, err := r.Remotes()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git remote: %v\n", err)
		return 1
	}
	for _, rem := range remotes {
		if verbose && len(rem.Config().URLs) > 0 {
			_, _ = fmt.Fprintf(inv.Stdout, "%s\t%s (fetch)\n%s\t%s (push)\n",
				rem.Config().Name, rem.Config().URLs[0], rem.Config().Name, rem.Config().URLs[0])
		} else {
			_, _ = fmt.Fprintln(inv.Stdout, rem.Config().Name)
		}
	}
	return 0
}

func gitRevParse(inv *Invocation, repoDir string, args []string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git rev-parse: %v\n", err)
		return 128
	}
	head, err := r.Head()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git rev-parse: %v\n", err)
		return 1
	}
	for _, a := range args {
		if a == "--abbrev-ref" {
			_, _ = fmt.Fprintln(inv.Stdout, head.Name().Short())
			return 0
		}
		if a == "--short" {
			_, _ = fmt.Fprintln(inv.Stdout, head.Hash().String()[:7])
			return 0
		}
	}
	_, _ = fmt.Fprintln(inv.Stdout, head.Hash().String())
	return 0
}

func gitTag(inv *Invocation, repoDir string) int {
	r, err := openGitRepo(repoDir)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git tag: %v\n", err)
		return 128
	}
	iter, err := r.Tags()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "git tag: %v\n", err)
		return 1
	}
	_ = iter.ForEach(func(ref *plumbing.Reference) error {
		_, _ = fmt.Fprintln(inv.Stdout, ref.Name().Short())
		return nil
	})
	return 0
}
