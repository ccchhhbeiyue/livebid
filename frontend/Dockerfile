# ===========================================================================
# livebid 前端镜像（阶段5-4）：Nginx 提供静态页 + 反代网关
# ===========================================================================
# 构建方式：直接 COPY 宿主机 `npm run build` 的产物（dist），不在镜像里跑 npm ci ——
# 镜像构建离线可用、可复现（README「部署」章节要求先 build 前端再 compose）。
# 反代规则见同目录 nginx.conf（与 vite.config.ts 的 dev 代理一一对应）。
# ===========================================================================
FROM docker.m.daocloud.io/library/nginx:alpine

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY dist /usr/share/nginx/html

EXPOSE 80
