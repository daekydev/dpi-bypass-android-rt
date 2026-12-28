//! Runtime configuration. The Android app sends this as a JSON string over JNI.

use crate::desync::{SplitPos, Strategy, StrategyKind};
use serde::{Deserialize, Serialize};
use std::net::SocketAddr;
use std::str::FromStr;

pub const DEFAULT_DOMAINS: &[&str] = &[
    "discord.com", "discord.gg", "discordapp.com", "discordapp.net", "discord.dev",
    "discord.co", "discord.new", "discord.media", "discordcdn.com", "discordstatus.com",
    "discordmerch.com", "discordactivities.com", "discordsays.com", "discord.gift",
    "discord.design", "discordpartygames.com", "dis.gd",
    "roblox.com", "rbx.com", "rbxcdn.com", "rbxfiles.com", "robloxlabs.com",
    "rbxtrk.com", "roblox.help", "roblox-ads.com", "rbxia.com", "rbxinfra.net",
    "rbxinfra.com", "roblox.com.tr",
];

fn default_true() -> bool {
    true
}
fn default_fake_ttl() -> u8 {
    8
}
fn default_fake_sni() -> String {
    "www.microsoft.com".to_string()
}
fn default_strategy() -> String {
    "tlsrec".to_string()
}
fn default_split() -> String {
    "middle".to_string()
}
fn default_timeout() -> u64 {
    4000
}
fn default_fallback_dns() -> String {
    "1.1.1.1:53".to_string()
}
fn default_endpoints() -> Vec<String> {
    vec![
        "https://1.1.1.1/dns-query".to_string(),
        "https://8.8.8.8/dns-query".to_string(),
    ]
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DohConfig {
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default = "default_endpoints")]
    pub endpoints: Vec<String>,
    #[serde(default = "default_timeout")]
    pub timeout_ms: u64,
}

impl Default for DohConfig {
    fn default() -> Self {
        DohConfig {
            enabled: true,
            endpoints: default_endpoints(),
            timeout_ms: default_timeout(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Config {
    /// "tlsrec" | "split" | "fake" | "none"
    #[serde(default = "default_strategy")]
    pub strategy: String,
    #[serde(default = "default_fake_ttl")]
    pub fake_ttl: u8,
    #[serde(default = "default_fake_sni")]
    pub fake_sni: String,
    /// "middle" | "sni" | byte offset
    #[serde(default = "default_split")]
    pub split: String,
    /// Apply desync only when the TLS SNI matches `domains`.
    #[serde(default)]
    pub domain_only: bool,
    #[serde(default)]
    pub domains: Vec<String>,
    #[serde(default)]
    pub doh: DohConfig,
    /// Plain UDP DNS used for domains that are not handled by DoH (root mode).
    #[serde(default = "default_fallback_dns")]
    pub fallback_dns: String,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            strategy: default_strategy(),
            fake_ttl: default_fake_ttl(),
            fake_sni: default_fake_sni(),
            split: default_split(),
            domain_only: false,
            domains: DEFAULT_DOMAINS.iter().map(|s| s.to_string()).collect(),
            doh: DohConfig::default(),
            fallback_dns: default_fallback_dns(),
        }
    }
}

impl Config {
    pub fn from_json(s: &str) -> anyhow::Result<Config> {
        let cfg: Config = serde_json::from_str(s)?;
        cfg.validate()?;
        Ok(cfg)
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|_| "{}".to_string())
    }

    pub fn validate(&self) -> anyhow::Result<()> {
        self.strategy().map_err(|e| anyhow::anyhow!("config: {e}"))?;
        self.split_pos().map_err(|e| anyhow::anyhow!("config: {e}"))?;
        if self.fake_ttl == 0 || self.fake_ttl > 64 {
            anyhow::bail!("config: fake_ttl 1..64 arasinda olmali");
        }
        if self.fallback_dns.parse::<SocketAddr>().is_err() {
            anyhow::bail!("config: fallback_dns gecerli bir IP:port degil");
        }
        if self.doh.enabled && self.doh.endpoints.is_empty() {
            anyhow::bail!("config: doh acik ama endpoints bos");
        }
        Ok(())
    }

    pub fn strategy_kind(&self) -> Result<StrategyKind, String> {
        StrategyKind::from_str(&self.strategy)
    }

    pub fn split_pos(&self) -> Result<SplitPos, String> {
        SplitPos::from_str(&self.split)
    }

    /// Build the full desync strategy.
    pub fn strategy(&self) -> Result<Strategy, String> {
        Ok(Strategy {
            kind: self.strategy_kind()?,
            fake_ttl: self.fake_ttl,
            fake_sni: if self.fake_sni.trim().is_empty() {
                None
            } else {
                Some(self.fake_sni.trim().to_ascii_lowercase())
            },
            split: self.split_pos()?,
        })
    }

    /// Lowercase domains used for DoH and domain gating.
    pub fn normalized_domains(&self) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        for d in &self.domains {
            let d = d.trim().trim_start_matches('.').trim_end_matches('.').to_ascii_lowercase();
            if !d.is_empty() && !out.contains(&d) {
                out.push(d);
            }
        }
        out
    }
}

/// Case-insensitive domain / subdomain match.
pub fn host_matches(host: &str, domains: &[String]) -> bool {
    let h = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if h.is_empty() {
        return false;
    }
    domains.iter().any(|d| {
        let d = d.trim().trim_start_matches('.').trim_end_matches('.').to_ascii_lowercase();
        if d.is_empty() {
            return false;
        }
        h == d
            || (h.len() > d.len()
                && h.ends_with(&d)
                && h.as_bytes()[h.len() - d.len() - 1] == b'.')
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_config_is_valid() {
        let cfg = Config::default();
        cfg.validate().unwrap();
        assert_eq!(cfg.strategy_kind().unwrap(), StrategyKind::TlsRecord);
        assert!(cfg.normalized_domains().contains(&"discord.com".to_string()));
        assert!(cfg.normalized_domains().contains(&"rbxcdn.com".to_string()));
    }

    #[test]
    fn json_roundtrip() {
        let cfg = Config::from_json(r#"{"strategy":"fake","fake_ttl":5,"domains":["Discord.com"],"split":"sni"}"#).unwrap();
        assert_eq!(cfg.strategy().unwrap().kind, StrategyKind::FakeTtl);
        assert_eq!(cfg.strategy().unwrap().fake_ttl, 5);
        assert_eq!(cfg.domains, vec!["Discord.com".to_string()]);
        let back = Config::from_json(&cfg.to_json()).unwrap();
        assert_eq!(back.strategy, "fake");
    }

    #[test]
    fn rejects_bad_config() {
        assert!(Config::from_json(r#"{"strategy":"bogus"}"#).is_err());
        assert!(Config::from_json(r#"{"fake_ttl":0}"#).is_err());
        assert!(Config::from_json(r#"{"unknown":1}"#).is_err());
        assert!(Config::from_json(r#"{"fallback_dns":"nope"}"#).is_err());
    }

    #[test]
    fn host_matching() {
        let d = vec!["discord.com".to_string(), "rbxcdn.com".to_string()];
        assert!(host_matches("discord.com", &d));
        assert!(host_matches("gateway.Discord.com.", &d));
        assert!(host_matches("tr.rbxcdn.com", &d));
        assert!(!host_matches("notdiscord.com", &d));
        assert!(!host_matches("discord.com.evil.net", &d));
        assert!(!host_matches("", &d));
    }
}
