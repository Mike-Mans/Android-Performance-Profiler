# Title + header block

A one-line tagline, a screenshot or GIF of the app, and links to the Report, Slides, Demo video and the Quick start (§3). This lets someone grasp what the project is within a few seconds.

## 1. Overview

### 1.1 Introduction

The problem, what the profiler measures (CPU, memory, battery and power rails, disk IO, network), what it produces, and which devices it supports. It ends with a 4–5 bullet list of features. *Purpose: what is this and why does it exist.*

### 1.2 Architecture

*Purpose: let someone find their way around the code.* It has four parts:

- a diagram of how data flows: device → on-device collector → ADB → backend → UI or export
- an annotated tree of the repo layout covering `app/`, `backend/`, `on_device/`, `schema/`, `scripts/` and `docs/`, one line each
- the tech stack in one short table
- the API and data format: a few key endpoints in a table, with links to `/docs` and `schema/`

## 2. Workload Classification & Results

(brief; every subsection links to the report)

### 2.1 Classification

The labels (idle, playback, scrolling, page-loading), the signals used, and the n-hot rule-based method in one paragraph. Optionally one small figure of a decision path. *Purpose: give an intuition, not a derivation.*

### 2.2 Experiments & Results

The devices and dataset in a sentence, one headline table (held-out and other-app accuracy) and one chart. Close with three bullets on known limitations, such as the meminfo observer effect. *Purpose: show that it works and where it doesn't.*

## 3. Getting Started

### 3.1 Prerequisites

Hardware (Pixel 9a or the emulator), Android SDK and ADB, JDK 21, and the Python version.

### 3.2 Installation

Build and install the APK, then set up the backend.

### 3.3 Usage

Connect over USB, wireless ADB or the emulator, run a profiling session, then view or export run history.

### 3.4 Reproducing the Experiments

The exact commands or scripts that regenerate the dataset and results, and where the output goes. *Purpose: replication, kept separate from everyday use.*

### 3.5 Troubleshooting

Known quirks such as the duplicate mDNS entries in wireless ADB and the JDK version. Keep it as a short list.

## 4. Team & Acknowledgments

Contributors, the course (UCLA CS 211), and a license line if you want one.

## How it differs from the slides and report

- The **README** says what the project is, where things are, and how to run it.
- The **slides** cover the story: what was challenging, the roadblocks, lessons learned, and what you'd do differently. None of that goes in the README.
- The **report** gives the full method and evaluation, threats to validity and future work. README §2 should read like an abstract of the report.
