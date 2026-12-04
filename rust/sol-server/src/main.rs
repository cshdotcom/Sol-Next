use sol_server::{AppState, ServerConfig, build_router};
use std::net::SocketAddr;
use tokio::net::TcpListener;
use tracing_subscriber::EnvFilter;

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

    let config = ServerConfig::from_env();
    let db_display = config.db_path.display().to_string();
    let ota_display = config.ota_root.display().to_string();

    let state = match AppState::from_config(config) {
        Ok(s) => s,
        Err(err) => {
            tracing::error!(error = %err, "failed to initialize sol-server state");
            std::process::exit(1);
        }
    };

    let boot_id = state.boot_id.as_ref().clone();
    let cleanup_task =
        sol_server::auth::spawn_cleanup_task(state.db.clone(), state.config.session_ttl_ms);
    let app = build_router(state);

    let addr: SocketAddr = match format!("{host}:{port}").parse() {
        Ok(a) => a,
        Err(err) => {
            tracing::error!(error = %err, host = %host, port = port, "invalid bind address");
            std::process::exit(1);
        }
    };

    let listener = match TcpListener::bind(addr).await {
        Ok(l) => l,
        Err(err) => {
            tracing::error!(error = %err, addr = %addr, "failed to bind TCP listener");
            std::process::exit(1);
        }
    };

    tracing::info!(
        addr = %addr,
        boot_id = %boot_id,
        db = %db_display,
        ota_root = %ota_display,
        "sol-server listening"
    );

    if let Err(err) = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal())
    .await
    {
        cleanup_task.abort();
        tracing::error!(error = %err, "server exited with error");
        std::process::exit(1);
    }
    cleanup_task.abort();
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
