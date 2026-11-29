# ==============================================================================
# 嵌入仓库补丁管理
#
# ysyxSoC 等目录是独立的 git 仓库, 主仓库只记录它们的 commit 哈希 (gitlink).
# 对它们的本地修改以 commit 形式保存在各自仓库中, 再导出为 patch/<仓库>/*.patch
# 随主仓库提交, 从而可以在任何地方由 "上游 BASE + 补丁" 还原.
#
#   make -C patch            同 check
#   make -C patch check      检查: 工作区是否干净 / 补丁是否过期 / gitlink 是否指向 HEAD
#   make -C patch export     导出 BASE..HEAD 为补丁, 并暂存补丁和 gitlink 到主仓库
#                            (标题不带 [PATCH n/m] 编号, 新增 commit 时旧补丁文件保持不变)
#   make -C patch apply      克隆缺失的仓库, 检出 BASE 并按顺序应用补丁
#   以上目标均可加 -<仓库> 后缀只处理单个仓库, 如 make -C patch export-ysyxSoC
#
# 新增仓库: 加入 REPOS, 并定义 <仓库>_URL / <仓库>_BRANCH / <仓库>_BASE (上游 commit),
# 可选 <仓库>_DIR (相对主仓库根目录的路径, 默认为仓库名) 和 <仓库>_POST (apply 后执行的命令)
# ==============================================================================

ROOT      := $(abspath ..)
WORK      ?= $(ROOT)
PATCH_DIR := $(abspath .)

REPOS := ysyxSoC rt-thread-am yosys-sta

# 仓库所在目录 (相对主仓库根目录)
repo_dir = $(or $($(1)_DIR),$(1))

ysyxSoC_URL    ?= https://github.com/OSCPU/ysyxSoC.git
ysyxSoC_BRANCH ?= ysyx6
ysyxSoC_BASE   ?= df38a4d93d1d71e621fe91b106d088bd33af984a
ysyxSoC_POST   ?= $(MAKE) -C $(WORK)/ysyxSoC dev-init

rt-thread-am_URL    ?= https://github.com/NJU-ProjectN/rt-thread-am.git
rt-thread-am_BRANCH ?= master
rt-thread-am_BASE   ?= 72ba231bb79db53f1c07920f2642ef20679faeff

# bin/ (iEDA) 与 pdk/ 不在仓库中, 需另行准备, 见 yosys-sta/README.md 末尾
yosys-sta_URL    ?= https://github.com/OSCPU/yosys-sta.git
yosys-sta_BRANCH ?= master
yosys-sta_BASE   ?= 72495ad5619a9d5053c3a2748db1b295d5df3fb4
yosys-sta_DIR    ?= npc/tools/yosys-sta

.DEFAULT_GOAL := check

# 列出 BASE..HEAD 中提交者或提交时间与作者不同的 commit (amend / rebase 后常见).
# apply 以作者作为提交者并沿用作者时间, 这些 commit 还原后哈希会变, CI 无法确认内容与 gitlink 一致
unreproducible = git log --format='%h%x09%an%x09%ae%x09%ad%x09%cn%x09%ce%x09%cd' --date=raw $($(1)_BASE)..HEAD \
	| awk -F'\t' '$$2 != $$5 || $$3 != $$6 || $$4 != $$7 { printf " %s", $$1 }'
unreproducible_hint = 以下 commit 的提交者或提交时间与作者不同, 还原后哈希会变:$$bad; \
	在 $(1) 中运行 git rebase --committer-date-is-author-date $($(1)_BASE) 修正

check:
	@$(MAKE) --no-print-directory -k $(addprefix check-,$(REPOS))

export: $(addprefix export-,$(REPOS))

apply: $(addprefix apply-,$(REPOS))

# 补丁是否过期用 patch-id 比较 (只看 diff 内容, 不受 git 版本和元数据影响).
# 嵌入仓库自己的子模块内的未提交修改不算 (如 ysyxSoC 的 make dev-init 给 rocket-chip 打的补丁),
# 子模块检出的 commit 变化仍会报告
check-%:
	@cd $(WORK)/$(call repo_dir,$*) 2>/dev/null && [ -e .git ] || { echo "[$*] 仓库不存在, 运行 make -C patch apply-$*"; exit 1; }; \
	ok=1; \
	if [ -n "$$(git status --porcelain --ignore-submodules=dirty)" ]; then \
		echo "[$*] 有未提交的修改, 不会进入补丁:"; git status --short --ignore-submodules=dirty | sed 's/^/        /'; ok=0; \
	fi; \
	cur=$$(git format-patch --stdout $($*_BASE)..HEAD | git patch-id --stable | cut -d' ' -f1); \
	saved=$$(cat $(PATCH_DIR)/$*/*.patch 2>/dev/null | git patch-id --stable | cut -d' ' -f1); \
	if [ "$$cur" != "$$saved" ]; then echo "[$*] 补丁与本地 commit 不一致, 运行 make -C patch export-$*"; ok=0; fi; \
	bad=$$($(call unreproducible,$*)); \
	if [ -n "$$bad" ]; then echo "[$*] $(call unreproducible_hint,$*)"; ok=0; fi; \
	link=$$(git -C $(ROOT) ls-files -s $(call repo_dir,$*) | awk '{print $$2}'); \
	if [ "$$link" != "$$(git rev-parse HEAD)" ]; then echo "[$*] 主仓库 gitlink 未指向当前 HEAD, 运行 make -C patch export-$*"; ok=0; fi; \
	if [ $$ok = 1 ]; then echo "[$*] OK, $$(git rev-list --count $($*_BASE)..HEAD) 个本地 commit"; else exit 1; fi

export-%:
	@cd $(WORK)/$(call repo_dir,$*) && \
	if [ -n "$$(git status --porcelain --ignore-submodules=dirty)" ]; then \
		echo "[$*] 有未提交的修改, 请先在 $* 中 commit:"; git status --short --ignore-submodules=dirty | sed 's/^/        /'; exit 1; \
	fi; \
	bad=$$($(call unreproducible,$*)); \
	if [ -n "$$bad" ]; then echo "[$*] $(call unreproducible_hint,$*)"; exit 1; fi; \
	mkdir -p $(PATCH_DIR)/$* && rm -f $(PATCH_DIR)/$*/*.patch && \
	git format-patch -q --no-numbered -o $(PATCH_DIR)/$* $($*_BASE)..HEAD && \
	git -C $(ROOT) add -A $(PATCH_DIR)/$* && \
	git -C $(ROOT) add $(WORK)/$(call repo_dir,$*) && \
	echo "[$*] 已导出 $$(ls $(PATCH_DIR)/$*/*.patch 2>/dev/null | wc -l) 个补丁, 补丁和 gitlink 已暂存, 请在主仓库 commit"

# 以补丁作者作为提交者并沿用作者时间, 使还原出的 commit 哈希与原 commit 一致
apply-%:
	@dst=$(WORK)/$(call repo_dir,$*); \
	if [ -e $$dst/.git ]; then echo "[$*] 已存在, 跳过 (如需重建请先删除 $$dst)"; exit 0; fi; \
	if [ -d $$dst ] && [ -n "$$(ls -A $$dst)" ]; then echo "[$*] $$dst 非空且不是 git 仓库, 请先处理"; exit 1; fi; \
	set -e; \
	git clone -q $($*_URL) $$dst; \
	cd $$dst; \
	git checkout -q -B $($*_BRANCH) $($*_BASE); \
	for p in $(PATCH_DIR)/$*/*.patch; do \
		[ -e "$$p" ] || continue; \
		info=$$(git mailinfo /dev/null /dev/null < $$p); \
		GIT_COMMITTER_NAME="$$(echo "$$info" | sed -n 's/^Author: //p')" \
		GIT_COMMITTER_EMAIL="$$(echo "$$info" | sed -n 's/^Email: //p')" \
		git am -q --whitespace=nowarn --committer-date-is-author-date $$p; \
	done; \
	link=$$(git -C $(ROOT) ls-files -s $(call repo_dir,$*) | awk '{print $$2}'); \
	if [ "$$link" = "$$(git rev-parse HEAD)" ]; then echo "[$*] 已还原, HEAD 与主仓库 gitlink 一致"; \
	else echo "[$*] 已还原, 但 HEAD ($$(git rev-parse --short HEAD)) 与主仓库 gitlink ($$(echo $$link | cut -c1-8)) 不同, 内容以补丁为准"; fi; \
	$(if $($*_POST),$($*_POST))

.PHONY: check export apply
