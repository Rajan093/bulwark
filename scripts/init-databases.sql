-- Runs once on first Postgres start. One database per service.
CREATE DATABASE orders;
CREATE DATABASE inventory;
CREATE DATABASE payments;
CREATE DATABASE agent;
CREATE DATABASE auth;
CREATE DATABASE notifications;
\connect agent
CREATE EXTENSION IF NOT EXISTS vector;   -- pgvector, used for policy-doc RAG
