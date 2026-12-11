/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import SsoIcon from '../nav/SsoIcon';

export default function SsoSignInGate({ label = 'SSO', error = null, onSignIn }) {
  return (
    <div
      role="region"
      aria-label="Single Sign-On"
      className="flex flex-1 items-center justify-center p-6"
    >
      <div className="smile-card flex w-full max-w-md flex-col items-center rounded-2xl p-8 text-center">
        <div className="mb-4 flex h-12 w-12 items-center justify-center rounded-xl bg-accent-soft text-accent">
          <SsoIcon className="h-6 w-6" />
        </div>
        <h2 className="m-0 text-lg font-bold text-ink">
          {error ? 'Authentication Unavailable' : 'Sign in to SMILE'}
        </h2>
        {error ? (
          <p
            role="alert"
            className="mt-3 rounded-lg bg-danger-soft px-4 py-2.5 text-sm text-danger"
          >
            {error}
          </p>
        ) : (
          <>
            <p className="mt-2 text-sm text-ink-muted">
              Your organization requires Single Sign-On to access chat and inference models.
            </p>
            <button
              type="button"
              onClick={onSignIn}
              className="smile-btn-primary mt-5 inline-flex items-center gap-2 rounded-xl px-5 py-2.5 text-sm font-semibold transition-colors cursor-pointer"
            >
              <SsoIcon className="h-4 w-4" />
              <span>Sign in with {label}</span>
            </button>
          </>
        )}
      </div>
    </div>
  );
}
