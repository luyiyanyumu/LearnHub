import test from 'node:test'
import assert from 'node:assert/strict'
import { numberedHeadingLevel } from './outlineHeading.js'

test('numbering infers levels in unstyled Chinese and English section headings', () => {
  for (const [title, level] of [
    ['第一章起点', 1], ['第 ２ 部分 实验', 1], ['第3节 光学', 2], ['一、样本选择', 1],
    ['（二）生长曲线', 2], ['CHAPTER Ⅲ — Results', 1], ['Part 4', 1], ['Section 4.1 Method', 2],
    ['1 Introduction', 1], ['２．３　背景', 2], [' 3.2.1. Design ', 3], ['1.2.3.4.5.6 最后一步', 6],
  ]) assert.equal(numberedHeadingLevel(title), level, title)
})

test('numbered heading fallback avoids prose, lists of data, references and printed page pointers', () => {
  for (const title of [
    null, '', '背景', '2026 年度', '1.2', '1.2.3.4.5.6.7 过深', '1 × a', '42 Result 41', '1 item',
    '第3章 目录……10', '一、标题\t33', 'Chapter 1 explains the results.', '第一节 这是一句话。', '3.1 标题\n正文',
    '1.1 示例' + '很长'.repeat(40), '第一章 引言，另起一段，', 'Section twelve',
  ]) assert.equal(numberedHeadingLevel(title), 0, title)
})
