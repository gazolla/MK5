# Contributing to MK5

We welcome contributions to MK5. This document outlines the process for contributing to the project.

## Development Environment

1. Ensure Java 21+ and JBang are installed on your system.
2. Fork the repository and clone it locally.
3. Use `jbang Refresh.java` to ensure all dependencies are downloaded and scripts compile successfully.
4. Run the system using `jbang Start.java`.

## Architecture Guidelines

MK5 uses a microkernel architecture. When adding features, adhere to the following principles:

- **Everything is a Plugin**: Core functionality should remain minimal. New features must be implemented as standalone plugins inside the `plugins/` directory.
- **Publish/Subscribe**: Plugins must communicate using the shared `Event` system over the Unix Domain Socket (`kernel.sock`). Do not establish direct connections between plugins.
- **Event Contracts**: Document the event types your plugin subscribes to and publishes.

## Code Standards

- Code must be written in Java 21 or higher.
- Maintain the JBang script format with appropriate `//DEPS` and `//SOURCES` declarations.
- Keep the console output clean. Use the `logger` plugin for debugging information instead of standard output, except when working on the `console` or `Start` modules.
- Ensure any LLM interactions or tools comply with the internal tool validation mechanisms.

## Pull Request Process

1. Create a branch for your feature or bug fix.
2. Write tests for your changes within the `tests/` directory.
3. Ensure the project boots without errors.
4. Submit a Pull Request with a description of the changes, the problem addressed, and how it was tested.
