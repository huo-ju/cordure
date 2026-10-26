The merge and provenance modules must remain pure: no file access, process calls,
global mutable state or third-party dependencies. Keep IO at the core CLI boundary.
