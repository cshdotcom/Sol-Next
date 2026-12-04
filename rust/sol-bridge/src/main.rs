//! Binary entry point for `sol-bridge`.

#![forbid(unsafe_code)]

use sol_bridge::{CliParseOutcome, parse_cli_args, run_bridge};
use std::process::ExitCode;
use tracing_subscriber::EnvFilter;

#[tokio::main]
async fn main() -> ExitCode {
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_target(false)
        .init();

    let raw_args: Vec<String> = std::env::args().skip(1).collect();
    let config = match parse_cli_args(raw_args) {
        Ok(CliParseOutcome::Help(usage)) => {
            print!("{usage}");
            return ExitCode::SUCCESS;
        }
        Ok(CliParseOutcome::Run(cfg)) => cfg,
        Err(err) => {
            eprintln!("error: {err}");
            return ExitCode::FAILURE;
        }
    };

    if let Err(err) = run_bridge(config).await {
        tracing::error!(error = %err, "sol-bridge terminated with error");
        eprintln!("error: {err}");
        return ExitCode::FAILURE;
    }

    ExitCode::SUCCESS
}
