use kram_desktop::{offline::OfflineRuntime, profiles};
use serde_json::Value;
use std::{
    io::{BufRead, Write},
    path::PathBuf,
};

fn main() {
    if let Err(error) = run() {
        eprintln!("{error}");
        std::process::exit(1);
    }
}
fn run() -> Result<(), String> {
    let args: Vec<String> = std::env::args().collect();
    if args.len() != 5 || args[1] != "--runtime" || args[3] != "--data" {
        return Err(
            "Usage: kram-offline --runtime BUNDLE_DIRECTORY --data PRIVATE_DATA_DIRECTORY".into(),
        );
    }
    let mut runtime = OfflineRuntime::new(PathBuf::from(&args[4]), PathBuf::from(&args[2]));
    println!("{}", serde_json::to_string(&runtime.start()?).unwrap());
    std::io::stdout().flush().map_err(|e| e.to_string())?;
    let client = profiles::client(None)?;
    for line in std::io::stdin().lock().lines() {
        let line = line.map_err(|e| e.to_string())?;
        if line == "stop" {
            break;
        }
        let response = (|| -> Result<Value, String> {
            let input: Value = serde_json::from_str(&line).map_err(|e| e.to_string())?;
            if input.get("command").and_then(Value::as_str) == Some("backup") {
                let path = runtime.backup(
                    input
                        .get("passphrase")
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                )?;
                return Ok(serde_json::json!({"backup":path}));
            }
            if input.get("command").and_then(Value::as_str) == Some("restore") {
                runtime.restore(
                    std::path::Path::new(input.get("path").and_then(Value::as_str).unwrap_or("")),
                    input
                        .get("passphrase")
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                )?;
                return Ok(serde_json::json!({"restored":true}));
            }
            if input.get("command").and_then(Value::as_str) == Some("start") {
                return serde_json::to_value(runtime.start()?).map_err(|e| e.to_string());
            }
            let (origin, token) = runtime
                .session
                .as_ref()
                .ok_or_else(|| "Offline runtime is stopped".to_owned())?;
            let method = input.get("method").and_then(Value::as_str).unwrap_or("GET");
            let path = input
                .get("path")
                .and_then(Value::as_str)
                .ok_or_else(|| "API path required".to_owned())?;
            let body = input.get("body").map(Value::to_string);
            serde_json::to_value(profiles::request(
                &client,
                origin,
                Some(token),
                method,
                path,
                body.as_deref(),
            )?)
            .map_err(|e| e.to_string())
        })();
        println!(
            "{}",
            match response {
                Ok(value) => value,
                Err(error) => serde_json::json!({"error":error}),
            }
        );
        std::io::stdout().flush().map_err(|e| e.to_string())?;
    }
    runtime.stop()
}
