package com.hermitix.net;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 注册表式路由（M0，TASK-004）。
 *
 * <p>职责（01 §11.3 类职责表）：路径+方法二元组注册表；未注册统一 404；
 * **契约表集中登记 = R7 落点**——每条路由登记时携带 {@link RouteMeta}
 * （鉴权要求/契约描述/错误码），契约漂移复评触发源（01 §8.4 R7）。
 */
public final class HttpRouter {

    /** 路由元数据：R7 契约表的一行（path/method/鉴权/契约描述/错误码）。 */
    public record RouteMeta(String path, String method, boolean authRequired,
                           boolean apiKeyAllowed, boolean requiresProject,
                           String requestDesc, String responseDesc, String errorCodes) {
        public RouteMeta {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(method, "method");
        }

        /** 兼容构造（TASK-014 前的 M0 注册）：api_key 不放行、无项目隔离强制。 */
        public RouteMeta(String path, String method, boolean authRequired,
                        String requestDesc, String responseDesc, String errorCodes) {
            this(path, method, authRequired, false, false, requestDesc, responseDesc, errorCodes);
        }

        /** 鉴权位简写（TASK-014 起 M1 端点族常用：契约描述列可后补）。 */
        public RouteMeta(String path, String method, boolean authRequired,
                        boolean apiKeyAllowed, boolean requiresProject) {
            this(path, method, authRequired, apiKeyAllowed, requiresProject, null, null, null);
        }

        /** 鉴权位最简写（M0 注册同款）。 */
        public RouteMeta(String path, String method, boolean authRequired) {
            this(path, method, authRequired, false, false, null, null, null);
        }
    }

    private record Route(RouteMeta meta, RouteHandler handler) {
    }

    private final ConcurrentMap<String, Route> routes = new ConcurrentHashMap<>();

    /**
     * 参数化路由（TASK-015）：path 含 {param} 段（如 /api/v1/projects/{projectId}），
     * 按注册序线性匹配——M1 端点族全部带路径参数；与 exact 表互斥（register 分流）。
     */
    private final java.util.List<ParamRoute> paramRoutes = new java.util.ArrayList<>();

    private record ParamRoute(java.util.regex.Pattern pattern, Route route) {
    }

    /**
     * 注册路由（重复 path+method 拒绝，防契约表隐式漂移）。
     *
     * @throws IllegalStateException path+method 已注册
     */
    public void register(RouteMeta meta, RouteHandler handler) {
        Objects.requireNonNull(handler, "handler");
        if (meta.path().contains("{")) {
            synchronized (paramRoutes) {
                for (ParamRoute pr : paramRoutes) {
                    if (pr.pattern().pattern().equals(paramPattern(meta.path()).pattern())
                            && pr.route().meta().method().equalsIgnoreCase(meta.method())) {
                        throw new IllegalStateException("路由重复注册: " + meta.method() + " " + meta.path()
                                + "（R7 契约表冲突，须先下线旧契约）");
                    }
                }
                paramRoutes.add(new ParamRoute(paramPattern(meta.path()), new Route(meta, handler)));
            }
            return;
        }
        Route prev = routes.putIfAbsent(key(meta.path(), meta.method()), new Route(meta, handler));
        if (prev != null) {
            throw new IllegalStateException("路由重复注册: " + meta.method() + " " + meta.path()
                    + "（R7 契约表冲突，须先下线旧契约）");
        }
    }

    /** {param} 段 → (\d+) 数字捕获组（契约参数均为 id 语义；文本参数后续按需扩展）。 */
    private static java.util.regex.Pattern paramPattern(String path) {
        StringBuilder sb = new StringBuilder("^");
        for (String seg : normalizePath(path).split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            sb.append('/');
            if (seg.startsWith("{") && seg.endsWith("}")) {
                // TASK-023：参数类型扩展——{name:text} 匹配非斜杠段（配置键含点/横线），默认数字 id
                String pname = seg.substring(1, seg.length() - 1);
                if (pname.endsWith(":text")) {
                    sb.append("([^/]+)");
                } else {
                    sb.append("(\\d+)");
                }
            } else {
                sb.append(java.util.regex.Pattern.quote(seg));
            }
        }
        sb.append('$');
        return java.util.regex.Pattern.compile(sb.toString());
    }

    /** 参数化路由解析（注册序优先；未命中 null）。 */
    private Route matchParam(String path, String method) {
        synchronized (paramRoutes) {
            for (ParamRoute pr : paramRoutes) {
                if (pr.route().meta().method().equalsIgnoreCase(method)
                        && pr.pattern().matcher(normalizePath(path)).matches()) {
                    return pr.route();
                }
            }
        }
        return null;
    }

    /** 是否已注册（启动期自检：契约表行数与端点清单一致性）。 */
    public boolean isRegistered(String path, String method) {
        if (routes.containsKey(key(path, method))) {
            return true;
        }
        return path.contains("{") && matchParam(path, method) != null;
    }

    /** 已注册路由数（R7 契约表规模，管理端契约漂移复评输入）。 */
    public int size() {
        return routes.size();
    }

    /**
     * 路由元数据查询（TASK-014：AuthFilter 鉴权决策输入；不含 handler，不触达业务）。
     *
     * @return 命中元数据；未命中 null（调用方不过鉴权、交 DispatcherHandler 404）
     */
    public RouteMeta lookup(String path, String method) {
        Route route = routes.get(key(path, method));
        if (route == null) {
            route = matchParam(path, method);
        }
        return route == null ? null : route.meta();
    }

    /**
     * 分发：命中则转 handler，未命中统一 404（含方法不匹配——契约表按 path+method 二元组）。
     *
     * @return true=已分发（handler 已接管响应）；false=未命中（调用方负责 404）
     */
    public boolean dispatch(io.netty.handler.codec.http.FullHttpRequest req,
                           io.netty.channel.ChannelHandlerContext ctx) {
        Route route = routes.get(key(req.uri(), req.method().name()));
        if (route == null) {
            route = matchParam(req.uri(), req.method().name());
        }
        if (route == null) {
            return false;
        }
        route.handler().handle(req, ctx);
        return true;
    }

    private static String key(String path, String method) {
        return method.toUpperCase(java.util.Locale.ROOT) + ' ' + normalizePath(path);
    }

    /** 去查询串（契约表按路径注册；查询参数由 handler 自行解释）。 */
    private static String normalizePath(String uri) {
        int q = uri.indexOf('?');
        return q >= 0 ? uri.substring(0, q) : uri;
    }
}