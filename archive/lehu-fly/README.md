# Archived: LeHu fly (MotionFly)

`MotionFly.kt` is the **LeHu-style fly (Testfly port)** that used to live at
`app/src/main/kotlin/com/nexoraclient/module/movement/MotionFly.kt`.

It was removed from the build together with every other module during the
module rework. The file is kept **byte-for-byte identical** and is deliberately
placed **outside the Gradle source set** (`app/src/main/kotlin`), so it is not
compiled, not shipped in the APK and cannot break the build.

## Why it is kept

The flight logic is meant to be reused. Nothing in it was changed or
"cleaned up" — same package, same settings, same behaviour.

## How to bring it back

1. Copy the file back into the source set:

   ```
   cp archive/lehu-fly/MotionFly.kt app/src/main/kotlin/com/nexoraclient/module/movement/
   ```

   (The `movement` folder can be re-created; the package declaration is still
   `com.rubidiumclient.module.movement`.)

2. Register it in `ModuleManager` (`app/src/main/kotlin/com/nexoraclient/module/ModuleManager.kt`):

   ```kotlin
   import com.rubidiumclient.module.movement.MotionFly
   ...
   init {
       registerAll(
           MotionFly()
       )
       ChatCommands.init()
   }
   ```

3. Everything the module depends on is still part of the core and was **not**
   removed: `BaseModule` / `ModuleCategory` / settings, `PacketEventBus`,
   `EntityTracker`, `CollisionGuard`, `MovementCompliance`.

## What it depends on

| Symbol | Where it lives now |
|---|---|
| `BaseModule`, `ModuleCategory` | `module/BaseModule.kt` |
| `PacketEvent`, `PacketEventBus` | `events/` |
| `EntityTracker` | `core/proxy/EntityTracker.kt` |
| `CollisionGuard` | `core/proxy/CollisionGuard.kt` |
| `MovementCompliance` | `core/proxy/MovementCompliance.kt` |

Its settings (`H Speed BPS`, `Up Speed BPS`, `Down Speed BPS`, `Glide`,
`Up H Factor`, `Down H Factor`, `Shortcut`) are plain `BaseModule` settings, so
the ClickGUI renders them with no extra work.
