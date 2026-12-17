.PHONY: web-dev-tmux

ACTION ?= start

# 在后台 tmux 中管理本地 Web 控制台（支持 ACTION=start|stop|restart|status|logs，可选 PORT）
web-dev-tmux:
	pnpm --dir web dev:tmux $(ACTION) $(PORT)
