# async-queue API

The queue engine and scheduling contracts live in `platform/libs/scheduler`.
This module exports no additional public types. Its API test checks the compiled output.

Run `./gradlew -PcontrolPlaneModules=all :async-queue-api:test` from the repository root.
