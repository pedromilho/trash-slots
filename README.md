# Trash Slots

Trash Slots adds five dedicated slots to Hytale's standard player inventory. It supports Hytale 0.7.7.

| Slot | Control | How it works |
| --- | --- | --- |
| 37 and 38 | Filters | Drag an item onto either slot to filter by item type. Shift + left-click to clear that filter. |
| 39 | Trash All | With at least one filter set, Shift + left-click to discard matching stacks from the main inventory and hotbar. |
| 40 | Restore | Shift + left-click to return the newest stack from the last discard batch to the Trash slot. Take it out before restoring another stack. Restore history lasts for the current session. |
| 41 | Trash | Drag stacks here to queue them for disposal when the inventory closes. Before closing, you can take out the newest queued stack first. |

## Install

Place the versioned JAR (`TrashSlots-<version>.jar`) in your Hytale `UserData/Mods` folder and enable **TrashSlots** for your world. When updating, replace the previous mod JAR. [Download from GitHub Releases](https://github.com/pedromilho/trash-slots/releases).

## Build from source

You need PowerShell, JDK 25 with `javac` and `jar` on your `PATH`, and `HytaleServer.jar` from a Hytale 0.7.7 installation.

From the repository root, run the build with the path to your server JAR.

```powershell
.\build.ps1 -ServerJar 'C:\path\to\HytaleServer.jar'
```

The build writes `build/TrashSlots.jar`. You can install it using the same steps as the release JAR.
