#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pytest 全局钩子。
设计初心：同步服务的默认端口是固定的 47821（真机上这是刻意的：手机记的是配对时的端口）。
          但测试里固定端口会互相撞车——尤其 Python 与本机安卓 JVM 测试并行跑时，
          后启动的一端会连到前一轮残留的监听上，证书对不上，报成「电脑证书指纹不符」，
          看起来像代码坏了，实际是测试互相踩。所以测试环境一律用随机端口。
数据源与口径：环境变量 PWGRAPH_SYNC_RANDOM_PORT，由 sync_server._resolve_port 读取。
上下游调用关系：pytest 自动加载；不影响生产运行（生产不设这个变量）。
"""
import os

# 在任何用例导入 sync_server 之前设好，避免读到旧值
os.environ["PWGRAPH_SYNC_RANDOM_PORT"] = "1"
