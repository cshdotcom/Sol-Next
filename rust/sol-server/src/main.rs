use sol_server::{AppState, ServerConfig, build_bridge_router, build_router};
use std::net::SocketAddr;
use tokio::net::TcpListener;
use tracing_subscriber::EnvFilter;

fn bind_address(host: &str, port: u16, bridge_only: bool) -> Option<SocketAddr> {
    let addr = if bridge_only {
        SocketAddr::new(
            host.parse()
                .ok()
                .or_else(|| host.strip_prefix('[')?.strip_suffix(']')?.parse().ok())?,
            port,
        )
    } else {
        format!("{host}:{port}").parse().ok()?
    };
    (!bridge_only || addr.ip().is_loopback()).then_some(addr)
}

#[tokio::main]
async fn main() {
    let filter = EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| EnvFilter::new("sol_server=info,warn"));
    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_target(false)
        .compact()
        .init();

    let host = std::env::var("SOL_AUTH_HOST").unwrap_or_else(|_| "127.0.0.1".to_string());
    let port: u16 = std::env::var("SOL_AUTH_PORT")
        .ok()
        .and_then(|s| s.parse().ok())
        .unwrap_or(18797);

    let bridge_only = std::env::var("SOL_SUB2_BRIDGE_ONLY").as_deref() == Ok("1");
    let Some(addr) = bind_address(&host, port, bridge_only) else {
        tracing::error!(
            bridge_only,
            "invalid bind address or non-loopback bridge listener"
        );
        std::process::exit(1);
    };

    let config = ServerConfig::from_env();
    let db_display = config.db_path.display().to_string();
    let ota_display = config.ota_root.display().to_string();

    let initialized = if bridge_only {
        AppState::bridge_from_config(config)
    } else {
        AppState::from_config(config)
    };
    let state = match initialized {
        Ok(s) => s,
        Err(err) => {
            tracing::error!(error = %err, "failed to initialize sol-server state");
            std::process::exit(1);
        }
    };

    let boot_id = state.boot_id.as_ref().clone();
    let cleanup_task = (!bridge_only).then(|| {
        sol_server::auth::spawn_cleanup_task(state.db.clone(), state.config.session_ttl_ms)
    });
    let app = if bridge_only {
        build_bridge_router(state)
    } else {
        build_router(state)
    };

    let listener = match TcpListener::bind(addr).await {
        Ok(l) => l,
        Err(err) => {
            tracing::error!(error = %err, addr = %addr, "failed to bind TCP listener");
            std::process::exit(1);
        }
    };

    if bridge_only {
        tracing::info!(addr = %addr, boot_id = %boot_id, "model bridge listening");
    } else {
        tracing::info!(
            addr = %addr,
            boot_id = %boot_id,
            db = %db_display,
            ota_root = %ota_display,
            "sol-server listening"
        );
    }

    let result = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal())
    .await;
    if let Some(cleanup_task) = cleanup_task {
        cleanup_task.abort();
    }
    if let Err(err) = result {
        tracing::error!(error = %err, "server exited with error");
        std::process::exit(1);
    }
}

#[cfg(test)]
#[test]
fn bridge_accepts_only_literal_loopback_addresses() {
    for host in ["127.0.0.1", "::1", "[::1]"] {
        assert!(bind_address(host, 18080, true).unwrap().ip().is_loopback());
    }
    for host in ["0.0.0.0", "[::]", "192.0.2.1", "example.invalid", ""] {
        assert!(bind_address(host, 18080, true).is_none());
    }
    assert!(bind_address("0.0.0.0", 18080, false).is_some());
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
    tracing::info!("shutdown signal received, draining connections");
}
