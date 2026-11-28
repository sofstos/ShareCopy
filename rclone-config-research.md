# rclone config persistence research

- Official RC docs: https://rclone.org/rc/
- `config/setpath` sets the path of the config file and takes parameter `path`.
- `config/paths` returns the active config path.
- `config/create` creates a remote config and supports `parameters`, `type`, and `opt` including `obscure` and `nonInteractive`.
- `config/listremotes` lists remotes in the config file and environment variables.
- `config/dump` returns the config contents as JSON.
- rclone forum report: https://forum.rclone.org/t/how-to-change-config-location-when-using-librclone/34455/5
  A librclone user set `RCLONE_CONFIG`, but config/create still wrote to the default `~/.config/rclone/rclone.config`, indicating that environment-only configuration can be ineffective in librclone. The official RC `config/setpath` endpoint is the reliable runtime mechanism.
