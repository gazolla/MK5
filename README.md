# MK5 (MicroKernel 5)

MK5 is a Java 21+ autonomous agent orchestration system based on a microkernel architecture. It utilizes JBang for script execution and dependency management. Core communication between system components relies on Unix Domain Sockets (UDS) implementing a publish/subscribe event model.

## Architecture

The system is built on a plugin-agnostic kernel that routes events between plugins at runtime. The boot sequence follows:

1. Kernel: Initializes the UDS socket (`kernel.sock`) and event processor.
2. PluginManager: Discovers, boots, and manages all other plugins.
3. Console: Provides the user interface.

Plugins operate independently and communicate by registering for specific event types. The architecture enforces separation of concerns, where orchestration acts as a planner and agent instances (Coder, Tester) execute tasks.

## Prerequisites

- Java 21 or higher
- JBang

## Usage

Start the system from the project root directory:

```bash
jbang Start.java
```

To recompile all JBang scripts in parallel, use the refresh utility:

```bash
jbang Refresh.java
```

## Project Structure

- `Start.java`: System entry point.
- `Refresh.java`: Utility to recompile scripts.
- `kernel/`: Contains the core microkernel implementation (`Kernel.java`).
- `plugins/`: Contains system plugins:
  - `agent`: Agent implementations.
  - `capability-registry`: Manages system capabilities.
  - `commandrouter`: Routes commands between components.
  - `console`: User interface plugin.
  - `dashboard`: System metrics and visualization.
  - `logger`: System logging.
  - `pluginmanager`: Manages plugin lifecycles.
  - `telegram`: Telegram integration.
  - `tool-validator`: Validates agent tool execution.
  - `workflow`: Workflow definitions.
  - `workflow-engine`: Executes workflows via finite state machines.
- `shared/`: Shared data structures, such as `Event.java`.
- `logs/`: System log output directory.
- `tests/`: Automated tests.
- `tools/`: System and agent tools.
- `workspace/`: Execution workspace for agents.
