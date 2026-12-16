import { Node, mergeAttributes } from '@tiptap/core'
import { calloutAttrs, calloutType, normalizeCalloutTitle } from './callout.js'

export const Callout = Node.create({
  name: 'callout',
  group: 'block',
  content: 'block+',
  defining: true,
  addAttributes() {
    return {
      type: {
        default: 'tip', rendered: false,
        parseHTML(el) {
          const prefix = 'md-callout-'
          const cls = Array.from(el.classList).find(c => c.startsWith(prefix))
          return calloutType(cls?.slice(prefix.length))
        },
      },
      title: {
        default: '', rendered: false,
        // aria-label also represents the fallback label of an untitled callout.
        parseHTML: el => normalizeCalloutTitle(el.getAttribute('data-callout-title')),
      },
    }
  },
  parseHTML() { return [{ tag: 'div', getAttrs: (el) => (el.classList.contains('md-callout') ? {} : false) }] },
  renderHTML({ node, HTMLAttributes }) {
    return ['div', mergeAttributes(HTMLAttributes, calloutAttrs(node.attrs.type, node.attrs.title)), 0]
  },
})
