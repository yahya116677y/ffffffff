# WebDisplays (Fabric, Minecraft 26.3)

In-game web browser screens, powered by [MCEF Modern](https://modrinth.com/mod/mcef-modern).

## Building

Every push builds the mod on GitHub: open the **Actions** tab, pick the latest run and
download the `webdisplays-jar` artifact. The jar inside is the mod.

To build locally you need JDK 25 and Gradle 9.8:

    gradle build

The jar ends up in `build/libs/` (ignore the `-sources.jar`).

## Running

Put the jar in `mods/` next to Fabric Loader, Fabric API and MCEF Modern (all for 26.3).
