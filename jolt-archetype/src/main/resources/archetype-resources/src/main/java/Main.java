package ${package};

import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.JoltConfig;
import in.jolt.Logger;
import in.jolt.RequestId;

public class Main {

    public static App create() {
        var app = Jolt.create(JoltConfig.defaults().problemJson(true));
        app.use(RequestId.middleware());
        app.use(Logger.json());
        app.feature(new TodoFeature());
        app.exposeRoutes();
        app.exposeAgentMap("Todos API");
        return app;
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        var server = create().listen(port).closeOnShutdown();
        System.out.println("Listening on http://127.0.0.1:" + server.port());
    }
}
