/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useMemo } from 'react';
import Markdown from 'react-markdown';
import remarkGemoji from 'remark-gemoji';
import remarkGfm from 'remark-gfm';
import SyntaxHighlighter from 'react-syntax-highlighter';
import { atomOneDark, atomOneLight } from 'react-syntax-highlighter/dist/esm/styles/hljs';
import rehypeKatex from 'rehype-katex';
import remarkMath from 'remark-math';
import { useTheme } from '@smile/ui';
import CopyButton from './CopyButton';
import { MarkdownImage, MarkdownLink } from './MediaContent';
import MermaidDiagram from './MermaidDiagram';
import { formatThinkingAsMarkdown } from '../thinkingUtils';
import 'katex/dist/katex.min.css';

function isMermaidChild(children) {
  const child = React.Children.toArray(children)[0];
  return (
    React.isValidElement(child) &&
    (child.props?.['data-mermaid'] != null ||
      /\blanguage-mermaid\b/.test(child.props?.className || ''))
  );
}

export default function TextContent({
  children,
  downloadable = false,
  streaming = false,
}) {
  const { isDark } = useTheme();

  const raw =
    typeof children === 'string'
      ? children
      : React.Children.toArray(children).join('');
  const markdown = formatThinkingAsMarkdown(raw);

  const components = useMemo(() => {
    const syntaxStyle = isDark ? atomOneDark : atomOneLight;

    const Pre = ({ children: preChildren }) => {
      if (isMermaidChild(preChildren)) {
        return <>{preChildren}</>;
      }
      return (
        <pre className="relative my-2.5 overflow-x-auto rounded-xl border border-line bg-surface-code p-0 text-xs">
          <CopyButton>{preChildren}</CopyButton>
          {preChildren}
        </pre>
      );
    };

    const Img = (props) => <MarkdownImage {...props} downloadable={downloadable} />;
    const Link = (props) => <MarkdownLink {...props} downloadable={downloadable} />;

    return {
      pre: Pre,
      img: Img,
      a: Link,
      code(props) {
        const { children: codeChildren, className, node, ...rest } = props;
        const language = /language-(\w+)/.exec(className || '');
        const lang = language ? language[1] : null;
        const code = String(codeChildren).replace(/\n$/, '');
        if (lang === 'mermaid') {
          return <MermaidDiagram chart={code} streaming={streaming} />;
        }
        const multiline = /[\r\n]/.exec(code);
        return multiline ? (
          <SyntaxHighlighter
            {...rest}
            PreTag="div"
            language={lang}
            style={syntaxStyle}
            showLineNumbers={true}
            wrapLongLines={true}
            customStyle={{ margin: 0, padding: '0.85rem 1rem', background: 'transparent', fontSize: '0.8rem' }}
          >
            {code}
          </SyntaxHighlighter>
        ) : (
          <code
            {...rest}
            className={`rounded bg-surface-code px-1.5 py-0.5 font-mono text-[0.82em] text-ink ${className || ''}`.trim()}
          >
            {codeChildren}
          </code>
        );
      },
      table({ children: tableChildren }) {
        return (
          <div className="my-2.5 overflow-x-auto rounded-lg border border-line">
            <table className="w-full border-collapse text-left text-xs">{tableChildren}</table>
          </div>
        );
      },
      th({ children: thChildren }) {
        return (
          <th className="border-b border-line bg-surface-muted/60 px-3 py-1.5 font-semibold text-ink">
            {thChildren}
          </th>
        );
      },
      td({ children: tdChildren }) {
        return <td className="border-b border-line px-3 py-1.5 text-ink">{tdChildren}</td>;
      },
      blockquote({ children: bqChildren }) {
        return (
          <blockquote className="my-2 border-l-3 border-accent/60 bg-surface-muted/40 px-3.5 py-2 text-xs text-ink-muted rounded-r-lg">
            {bqChildren}
          </blockquote>
        );
      },
    };
  }, [downloadable, streaming, isDark]);

  return (
    <div className="min-w-0 break-words text-sm leading-relaxed text-ink [&_p]:my-2 [&_p:first-child]:mt-0 [&_p:last-child]:mb-0 [&_ul]:my-2 [&_ul]:list-disc [&_ul]:pl-5 [&_ol]:my-2 [&_ol]:list-decimal [&_ol]:pl-5 [&_h1]:text-lg [&_h1]:font-bold [&_h1]:my-2 [&_h2]:text-base [&_h2]:font-bold [&_h2]:my-2 [&_h3]:text-sm [&_h3]:font-bold [&_h3]:my-1.5">
      <Markdown
        remarkPlugins={[remarkGfm, remarkGemoji, remarkMath]}
        rehypePlugins={[rehypeKatex]}
        components={components}
      >
        {markdown}
      </Markdown>
    </div>
  );
}
